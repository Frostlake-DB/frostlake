/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.executor;

import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.KeyContexts;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Whether a dynamic table may be refreshed by the change of its input instead of by its whole query: the one place
 * that says so, and that names the reason where it may not. The rule is the query's alone; what a single refresh
 * finds beside it - no rows kept from the refresh before, an input replaced - is told by
 * {@link DynamicTableDeltaRefresher}, in the same words.
 *
 * <p>A table refreshes by its input's change when it does not refresh in FULL, its query answers the same rows for
 * the same input rows (see {@link RepeatableRefreshQuery}) and is one block of one of these two shapes:
 * <ul>
 *   <li><b>rows of one relation</b>: {@code SELECT items FROM relation [, LATERAL FLATTEN(…) …] [WHERE condition]} -
 *       each row of the relation answers no, one or several rows of the table, whatever the other rows hold;</li>
 *   <li><b>the first row of each key</b>: {@code SELECT items FROM table [WHERE condition] QUALIFY 1 =
 *       ROW_NUMBER() OVER (PARTITION BY columns ORDER BY keys)}, or the comparison written the other way round -
 *       the rows of one key answer at most one row of the table, whatever the rows of the other keys hold.</li>
 * </ul>
 * The relation is a stored table or, for the first shape, a dynamic table; it stands first in FROM and is read
 * whole, as it is now. Every item, condition and key is computed from its row alone: no subquery, no aggregate, no
 * window but the one in QUALIFY, no star but a select item's own, and no condition or window key that reads a
 * select item computed from the row (a column's own name is the column). The key's columns are columns of the
 * table, none with a collation. Everything else - a join, a set operation, a grouping, DISTINCT, ORDER BY, LIMIT, a
 * common table expression, a view, another window - takes the whole query.
 */
final class DynamicTableDeltaRule {

    /** What the rule answers for a query it follows. */
    static final String DELTA = "DELTA";

    private final Catalog catalog;
    private final FunctionRegistry functions;
    private String refusal;

    private DynamicTableDeltaRule(final Catalog catalog, final FunctionRegistry functions) {
        this.catalog = catalog;
        this.functions = functions;
    }

    /**
     * Judges a dynamic table's query.
     *
     * @param catalog      the catalog
     * @param functions    the functions, which tell an aggregate and a built-in
     * @param database     the database the table lives in
     * @param schema       the schema it lives in
     * @param dynamicTable the dynamic table
     * @param definitions  what its query reads beside its inputs' rows ({@link RepeatableRefreshQuery#definitions}),
     *                     or null where it is not repeatable
     * @param into         receives the shape of a query the rule follows
     * @return {@link #DELTA}, or the reason the table takes its whole query
     */
    static String judge(final Catalog catalog, final FunctionRegistry functions, final String database,
                        final String schema, final DynamicTable dynamicTable, final String definitions,
                        final List<DeltaRefreshShape> into) {
        if (dynamicTable.refreshesFull()) {
            return "the table refreshes in FULL";
        }
        if (definitions == null) {
            return "the query may answer other rows for the same input rows";
        }
        final FrostlakeParser.SelectStatementContext query = ChangeTrackedQuery.query(dynamicTable);
        if (query == null) {
            return "the query does not parse";
        }
        final DynamicTableDeltaRule rule = new DynamicTableDeltaRule(catalog, functions);
        final DeltaRefreshShape shape;
        try {
            shape = rule.shapeOf(query, dynamicTable.getDefinitionDatabase() != null
                ? dynamicTable.getDefinitionDatabase() : database, dynamicTable.getDefinitionDatabase() != null
                ? dynamicTable.getDefinitionSchema() : schema);
        } catch (final RuntimeException unread) {
            return "the query's input does not resolve";
        }
        if (shape == null) {
            return rule.refusal;
        }
        into.add(shape);
        return DELTA;
    }

    private DeltaRefreshShape refuse(final String reason) {
        refusal = reason;
        return null;
    }

    private DeltaRefreshShape shapeOf(final FrostlakeParser.SelectStatementContext query, final String database,
                                      final String schema) {
        if (query.withClause() != null) {
            return refuse("the query has a common table expression");
        }
        if (query.selectOperand().size() != 1) {
            return refuse("the query is a set operation");
        }
        if (query.orderByClause() != null || query.limitClause() != null || query.fetchClause() != null) {
            return refuse("the query orders or limits its rows");
        }
        final FrostlakeParser.SelectClauseContext block = query.selectOperand(0).selectClause();
        if (block == null) {
            return refuse("the query is not one SELECT block");
        }
        if (block.DISTINCT() != null || block.topClause() != null || block.intoClause() != null) {
            return refuse("the query has DISTINCT, TOP or INTO");
        }
        if (block.groupByClause() != null || block.havingClause() != null || block.connectByClause() != null) {
            return refuse("the query groups its rows");
        }
        final FrostlakeParser.TableExpressionContext from = block.tableExpression();
        if (from == null) {
            return refuse("the query reads no relation");
        }
        if (!from.joinClause().isEmpty()) {
            return refuse("the query joins");
        }
        final FrostlakeParser.TableReferenceContext input = from.tableReference(0);
        if (!plainRelation(input)) {
            return refuse("the first FROM item is not a relation read whole, as it is now");
        }
        final boolean keyed = block.qualifyClause() != null;
        for (int i = 1; i < from.tableReference().size(); i++) {
            if (keyed) {
                return refuse("a QUALIFY over more than one FROM item");
            }
            if (!flattens(from.tableReference(i))) {
                return refuse("a FROM item beside the input that is no FLATTEN of its row");
            }
        }
        final FrostlakeParser.SelectListContext list = block.selectList();
        if (list.COMMA().size() >= list.selectItem().size()) {
            return refuse("the select list ends with a comma");
        }
        final Map<String, ParserRuleContext> computed = new LinkedHashMap<>();
        for (final FrostlakeParser.SelectItemContext item : list.selectItem()) {
            if (SelectItemAccessors.isObjectStarItem(item)) {
                return refuse("a select item builds an object of every column");
            }
            if (!SelectItemAccessors.isExprItem(item)) {
                continue;
            }
            final ParserRuleContext expression = SelectItemAccessors.getItemExpression(item);
            if (!rowLocal(expression)) {
                return refuse("a select item is not computed from its row alone");
            }
            if (SelectItemAccessors.getItemAlias(item) != null) {
                computed.put(SelectItemAccessors.getItemAlias(item).toUpperCase(Locale.ROOT), expression);
            }
        }
        if (block.whereClause() != null && !rowLocal(block.whereClause())) {
            return refuse("the WHERE condition is not computed from its row alone");
        }
        // The input, in the schema the query's bare names are read in.
        final FrostlakeParser.TableQualifiedNameContext name = input.tableSource().tableQualifiedName();
        final String[] parts = catalog.withoutAccount(ParseTreeText.qualifiedNameParts(name), 3);
        final Database holder = catalog.databaseExact(parts.length == 3 ? parts[0] : database);
        final Schema container = holder == null ? null : holder.schemaExact(parts.length >= 2
            ? parts[parts.length - 2] : schema);
        final String relation = parts[parts.length - 1];
        if (container == null || container.hasViewExact(relation)) {
            return refuse("the input is a view");
        }
        final Table table = container.tableExact(relation);
        final DynamicTable upstream = table == null && container.hasDynamicTable(relation)
            ? container.getDynamicTable(relation) : null;
        if (table == null && upstream == null) {
            return refuse("the input is no table and no dynamic table");
        }
        final List<TableColumn> columns = table != null ? table.getColumns() : upstream.getResolvedColumns();
        if (columns == null) {
            return refuse("the input's columns are not known");
        }
        for (final TableColumn column : columns) {
            if (column.getCollation() != null) {
                return refuse("a column of the input has a collation");
            }
            // A select item that is a column of the input under its own name is the column wherever it is named.
            final String columnName = column.getName().toUpperCase(Locale.ROOT);
            final ParserRuleContext item = computed.get(columnName);
            if (item instanceof FrostlakeParser.ValueExprContext) {
                final FrostlakeParser.ExpressionContext value = ((FrostlakeParser.ValueExprContext) item).expression();
                if (value instanceof FrostlakeParser.QualifiedNameExprContext) {
                    final String[] named = ParseTreeText.qualifiedNameParts(
                        ((FrostlakeParser.QualifiedNameExprContext) value).qualifiedName());
                    if (named[named.length - 1].toUpperCase(Locale.ROOT).equals(columnName)) {
                        computed.remove(columnName);
                    }
                }
            }
        }
        // What the conditions read is the input's alone: no select item computed from the row.
        if (block.whereClause() != null
                && QualifyAliasReads.unread(block.whereClause(), computed, functions).size() != computed.size()) {
            return refuse("the WHERE condition reads a select item");
        }
        final String qualifier = qualifierOf(input, parts);
        int[] keyColumns = null;
        if (keyed) {
            if (table == null) {
                return refuse("a QUALIFY over a dynamic table");
            }
            if (QualifyAliasReads.unread(block.qualifyClause(), computed, functions).size() != computed.size()) {
                return refuse("the QUALIFY condition reads a select item");
            }
            keyColumns = keyColumns(block.qualifyClause(), table, qualifier);
            if (keyColumns == null) {
                return null;
            }
        }
        final String fromText = lineageFrom(from, input, relation);
        final String lineage = qualifier + "." + DynamicTableDeltaRefresher.PLACE_COLUMN;
        final StringBuilder tail = new StringBuilder(" FROM ").append(fromText);
        if (block.whereClause() != null) {
            tail.append(' ').append(ParseTreeText.getOriginalText(block.whereClause()));
        }
        if (keyed) {
            tail.append(' ').append(ParseTreeText.getOriginalText(block.qualifyClause()));
        }
        final boolean oneToOne = !keyed && block.whereClause() == null && from.tableReference().size() == 1;
        final String written = String.join(".", ParseTreeText.qualifiedNameParts(name)).toUpperCase(Locale.ROOT);
        // The rows of a table read alone are known by the identity of the row each came from, as a view's are.
        final boolean identified = table != null && !keyed && from.tableReference().size() == 1;
        return new DeltaRefreshShape(table, upstream, written, relation.toUpperCase(Locale.ROOT),
            "SELECT " + ParseTreeText.getOriginalText(list) + ", " + lineage + tail,
            oneToOne ? null : "SELECT " + lineage + tail, keyColumns, identified);
    }

    /** Whether a FROM item is a relation's name and nothing else: no time travel, no sample, no pivot. */
    private static boolean plainRelation(final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        return reference.LATERAL() == null && source != null && source.tableQualifiedName() != null
            && source.timeTravelClause() == null && reference.identifierList() == null
            && reference.pivotClause() == null && reference.unpivotClause() == null
            && reference.matchRecognizeClause() == null && reference.sampleClause() == null;
    }

    /** Whether a FROM item is a FLATTEN, in TABLE(…) or not, whose arguments are computed from the input's row. */
    private boolean flattens(final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        if (source == null || reference.pivotClause() != null || reference.unpivotClause() != null
                || reference.matchRecognizeClause() != null || reference.sampleClause() != null) {
            return false;
        }
        if (source.FLATTEN() != null) {
            return source.overClause() == null && rowLocal(source);
        }
        final FrostlakeParser.FunctionNameContext called;
        if (source.TABLE() != null && source.expression() != null) {
            called = firstCall(source.expression());
        } else if (source.tableFunctionExpr() != null) {
            called = source.tableFunctionExpr().functionName();
        } else {
            return false;
        }
        final String[] parts = called == null ? null : ParseTreeText.functionNameParts(called);
        return parts != null && parts.length == 1 && "FLATTEN".equalsIgnoreCase(parts[0]) && rowLocal(source);
    }

    private static FrostlakeParser.FunctionNameContext firstCall(final ParseTree node) {
        if (node instanceof FrostlakeParser.FunctionNameContext) {
            return (FrostlakeParser.FunctionNameContext) node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final FrostlakeParser.FunctionNameContext found = firstCall(node.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Whether an expression is computed from the row it is given alone: nothing a repeatable query may not write,
     * no subquery, no window, no aggregate and no star of every column.
     */
    private boolean rowLocal(final ParseTree expression) {
        return RepeatableRefreshQuery.answersFromItsRow(expression, functions)
            && !UnreadColumnPruning.containsAggregate(expression, functions) && plain(expression);
    }

    private static boolean plain(final ParseTree node) {
        if (node instanceof FrostlakeParser.OverClauseContext
                || node instanceof FrostlakeParser.FunctionCallStarExprContext) {
            return false;
        }
        if (node instanceof TerminalNode) {
            return ((TerminalNode) node).getSymbol().getType() != FrostlakeParser.STAR
                || node.getParent() instanceof FrostlakeParser.MultiplicativeExprContext;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!plain(node.getChild(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Where the key's columns stand in the table, for {@code QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY columns
     * ORDER BY keys)} and the comparison written the other way round; null, with the reason noted, for any other.
     */
    private int[] keyColumns(final FrostlakeParser.QualifyClauseContext qualify, final Table table,
                             final String qualifier) {
        final FrostlakeParser.BooleanExprContext condition = qualify.booleanExpr();
        final ParserRuleContext compared = condition instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) condition).expression() : null;
        if (!(compared instanceof FrostlakeParser.ComparisonExprContext)
                || ((FrostlakeParser.ComparisonExprContext) compared).op.getType() != FrostlakeParser.EQ) {
            refuse("the QUALIFY condition is not ROW_NUMBER() OVER (…) = 1");
            return null;
        }
        final FrostlakeParser.ComparisonExprContext comparison = (FrostlakeParser.ComparisonExprContext) compared;
        final FrostlakeParser.ExpressionContext left = comparison.expression(0);
        final FrostlakeParser.ExpressionContext right = comparison.expression(1);
        final FrostlakeParser.ExpressionContext call = isOne(left) ? right : isOne(right) ? left : null;
        if (!(call instanceof FrostlakeParser.FunctionCallExprContext)) {
            refuse("the QUALIFY condition is not ROW_NUMBER() OVER (…) = 1");
            return null;
        }
        final FrostlakeParser.FunctionCallExprContext window = (FrostlakeParser.FunctionCallExprContext) call;
        final String[] called = ParseTreeText.functionNameParts(window.functionName());
        final FrostlakeParser.OverClauseContext over = window.overClause();
        if (called == null || called.length != 1 || !"ROW_NUMBER".equalsIgnoreCase(called[0])
                || window.functionArgList() != null || over == null || window.getChildCount() != 4) {
            refuse("the QUALIFY condition is not ROW_NUMBER() OVER (…) = 1");
            return null;
        }
        if (over.partitionByClause() == null || over.orderByClause() == null || over.windowFrame() != null) {
            refuse("the window has no PARTITION BY, no ORDER BY, or a frame");
            return null;
        }
        for (final FrostlakeParser.OrderItemContext key : over.orderByClause().orderItem()) {
            if (!rowLocal(key)) {
                refuse("a window ORDER BY key is not computed from its row alone");
                return null;
            }
        }
        final List<ParserRuleContext> keys = KeyContexts.partitionKeys(over.partitionByClause());
        final List<Integer> places = new ArrayList<>();
        for (final ParserRuleContext key : keys) {
            if (!(key instanceof FrostlakeParser.QualifiedNameExprContext)) {
                refuse("a PARTITION BY key is not a column of the table");
                return null;
            }
            final String[] named = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) key).qualifiedName());
            if (named.length > 2 || named.length == 2 && !named[0].equals(canonical(qualifier))
                    || !table.hasColumn(named[named.length - 1])) {
                refuse("a PARTITION BY key is not a column of the table");
                return null;
            }
            places.add(Integer.valueOf(table.getColumnIndex(named[named.length - 1])));
        }
        final int[] columns = new int[places.size()];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = places.get(i).intValue();
        }
        return columns;
    }

    private static boolean isOne(final FrostlakeParser.ExpressionContext expression) {
        return expression instanceof FrostlakeParser.LiteralExprContext
            && ((FrostlakeParser.LiteralExprContext) expression).literal().INTEGER_LITERAL() != null
            && "1".equals(expression.getText());
    }

    /** A name as written, as the catalog spells it: a quoted one without its quotes, any other in upper case. */
    private static String canonical(final String written) {
        return written.length() > 1 && written.charAt(0) == '"' && written.charAt(written.length() - 1) == '"'
            ? written.substring(1, written.length() - 1).replace("\"\"", "\"") : written.toUpperCase(Locale.ROOT);
    }

    /** The name a column of the input is qualified by: its alias, else its bare name. */
    private static String qualifierOf(final FrostlakeParser.TableReferenceContext input, final String[] parts) {
        if (input.aliasName() != null) {
            return ParseTreeText.getOriginalText(input.aliasName());
        }
        if (input.nonJoinKeywordIdentifier() != null) {
            return ParseTreeText.getOriginalText(input.nonJoinKeywordIdentifier());
        }
        return SqlIdentifiers.spellCanonicalEscaped(parts[parts.length - 1]);
    }

    /**
     * The FROM clause as the query over a set of the input's rows reads it: an input written with a qualified name
     * and no alias takes its bare name as one, so the rows standing for it answer the qualifier the query writes.
     */
    private static String lineageFrom(final FrostlakeParser.TableExpressionContext from,
                                      final FrostlakeParser.TableReferenceContext input, final String relation) {
        final String text = ParseTreeText.getOriginalText(from);
        final String[] parts = ParseTreeText.qualifiedNameParts(input.tableSource().tableQualifiedName());
        if (parts.length < 2 || input.aliasName() != null || input.nonJoinKeywordIdentifier() != null) {
            return text;
        }
        final int after = input.tableSource().getStop().getStopIndex() + 1 - from.getStart().getStartIndex();
        return text.substring(0, after) + " AS " + SqlIdentifiers.spellCanonicalEscaped(relation)
            + text.substring(after);
    }
}
