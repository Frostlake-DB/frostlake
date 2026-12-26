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

import dev.frostlake.executor.commands.MultiTableInsertShape;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.ExpressionSource;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.LiteralType;
import dev.frostlake.executor.expressions.SequenceRead;
import dev.frostlake.executor.expressions.SourcePosition;
import dev.frostlake.executor.expressions.SubqueryExpression;
import dev.frostlake.executor.expressions.UnaryOperationExpression;
import dev.frostlake.executor.expressions.UnaryOperator;
import dev.frostlake.functions.table.Getnextval;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Parameter;
import dev.frostlake.metastore.model.Procedure;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.View;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.Row;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the operators EXPLAIN lists for a statement, arranged as the account arranges them (live-verified).
 *
 * <ul>
 *   <li>A SELECT reads its FROM list, then a Filter for its WHERE, an Aggregate for a GROUP BY, a DISTINCT or an
 *       aggregate in its select list (a GroupingSets for ROLLUP, CUBE and GROUPING SETS), a Filter for a HAVING — under
 *       the Aggregate for a condition that holds no aggregate — a WindowFunction, a Filter for a QUALIFY, and a Sort, a
 *       Limit or one SortWithLimit. A view and a common table expression read as the query they stand for.</li>
 *   <li>A join lists first the side that holds fewer rows. When both hold as many, an inner join lists the right
 *       one first, a FULL JOIN the left one, and a LEFT or RIGHT JOIN the side whose rows are not all kept. A
 *       condition that equates the two sides makes an InnerJoin, with a JoinFilter over the second side; any other
 *       makes a CartesianJoin, as tables written with commas and no such condition in the WHERE do. An outer join
 *       that keeps its second side filters the first, and one that keeps its first side filters the second above its
 *       JoinFilter.</li>
 *   <li>UNION ALL is one UnionAll over its operands and UNION an Aggregate over one, each operand aggregated first
 *       when there are three or more; INTERSECT is a SemiJoin and EXCEPT an AntiJoin of the aggregated operands, under
 *       two Aggregates.</li>
 *   <li>A sampled source stands under an operator the plan numbers and does not list, two of them for a sample of a
 *       fixed number of rows; FLATTEN and SPLIT_TO_TABLE are a Flatten over what stands before them.</li>
 *   <li>A DML statement is a Result naming the counts it answers, over the write, over what it reads: an UPDATE or a
 *       DELETE its target joined with its other tables, a MERGE its source joined with its target by the clauses it
 *       carries, a COPY an ExternalScan of the stage it loads or the Unload of what it reads.</li>
 *   <li>A CREATE TABLE … AS SELECT and a materialized view are a bare Result over the CreateTableAsSelect of what their
 *       query reads; any other statement an EXPLAIN takes is a bare Result.</li>
 * </ul>
 *
 * <p>Each operator lists the expressions it computes as the account resolves them, spelled by
 * {@link PlanExpressionText}: the Result the columns the query answers, a star as the columns it stands for and a
 * bare NULL left out; a scan the columns the statement reads of its table, in the table's order, and none, with no
 * partition assigned, when it reads none; a Filter its conditions, those of a derived table's and of the query over it
 * as one; a join its keys and its other conditions over both sides, and an outer join's Filter the keys it checks; an
 * Aggregate the aggregate calls it computes and the keys it groups by, a GroupingSets its aggregate calls alone; a
 * WindowFunction its windows; a Sort its keys, a Limit its row count and its offset; a union's Result each column over
 * its operands, {@code UNION_ALL(ET.A, EU.A)}. A LIMIT 0 reads a Generator of no rows, and the Result then lists
 * nothing (live-verified).
 *
 * <p>What the account's optimizer does beyond that is not reproduced: a condition over one relation stays above an outer
 * join, three and more tables join in the order written, a query the account answers from metadata still reads its
 * table, a correlated IN and EXISTS are no joins, a filter or a join over empty tables is no Generator, a condition
 * over more than one relation is not weighed by their statistics, no condition over a table of more than
 * {@link #MOST_WEIGHED_ROWS} rows is, a Sort or a ranking window straight over a scan lists its table once, and an
 * ORDER BY over a union names the union's columns.
 */
final class PlanBuilder {

    private static final List<String> NONE = Collections.<String>emptyList();

    /** The ranking functions whose window reads its scan twice (see readTwiceForWindows). */
    private static final Set<String> SCAN_TWICE_RANKINGS = Set.of("ROW_NUMBER", "RANK", "DENSE_RANK");

    /** The offset functions whose window reads its scan twice when it partitions nothing (see readTwiceForWindows). */
    private static final Set<String> SCAN_TWICE_OFFSETS = Set.of("LAG", "LEAD");

    /** How a condition counts the rows of an EXISTS that is no step of its own. */
    private static final String ROWS_COUNTED = "RowCount(ConstantSubquery0) > 0";

    /** The counts a MERGE answers. */
    private static final String MERGE_INSERTS = "number of rows inserted";
    private static final String MERGE_UPDATES = "number of rows updated";
    private static final String MERGE_DELETES = "number of rows deleted";

    /** What a key's check against NULL adds to the key. */
    private static final String NOT_NULL = " IS NOT NULL";

    /** The most rows a table may hold for its values to be read, once a plan, for what they settle. */
    private static final long MOST_WEIGHED_ROWS = 2_000_000L;

    /** How deep views may stand in views before a plan stops reading them. */
    private static final int DEEPEST_VIEW = 32;

    private final QueryExecutor executor;
    /** The stored values the plan weighs, read once per plan (see PlanConstants#storedRange). */
    private StoredColumnValues storedValues;

    /** The FROM list item each table reference stands for, from when its SELECT is entered until it is planned. */
    private final Map<FrostlakeParser.TableReferenceContext, PlanFromItem> pending = new IdentityHashMap<>();
    /** Whether the SELECT being planned reads every relation's columns with an unqualified star. */
    private boolean starsEveryRelation;

    /** The plans of table references planned ahead of the list they stand in, until that list takes them. */
    private final Map<FrostlakeParser.TableReferenceContext, PlanNode> plannedAhead = new IdentityHashMap<>();

    /** What each SELECT gathers while it is planned. */
    private final Map<FrostlakeParser.SelectClauseContext, PlanSelect> selects = new IdentityHashMap<>();
    /** The rows of the Generator a select of constants over catalog tables reads (see #constantRows). */
    private final Map<FrostlakeParser.SelectClauseContext, Long> constantReads = new IdentityHashMap<>();

    /** The steps planned ahead of the statement's own (see #plannedAsStep). */
    private final List<PlanNode> steps = new ArrayList<>();
    /** What a condition planned as a step tests of it. */
    private final Map<FrostlakeParser.BooleanExprContext, String> stepTests = new IdentityHashMap<>();
    /** Whether the operand planned next names its columns even where it reads no row (see {@link #setOperandPlan}). */
    private boolean namesUnread;
    /** The handler functions the select list being printed calls, in the order met. */
    private final Set<String> handlerCalls = new LinkedHashSet<>();

    /** The scans whose columns the plan resolves names to. */
    private final Set<PlanNode> resolvedScans = Collections.newSetFromMap(new IdentityHashMap<PlanNode, Boolean>());

    /** Every expression printed for the statement. */
    private final List<PlanExpressionText> printers = new ArrayList<>();
    /** The RecursiveWithClause of each recursive common table expression whose term is being planned, by its name. */
    private final Map<String, PlanNode> recursions = new HashMap<>();

    /** Whether a select item kept its written text, so the columns the statement reads are not all known. */
    private boolean itemsWritten;

    /** The database and schema the names of a view's body are read in, while that body is planned. */
    private String[] scope;

    private int viewDepth;

    PlanBuilder(final QueryExecutor executor) {
        this.executor = executor;
    }

    /**
     * A query's plan: a Result, computing the columns the query answers, over what the query reads; its scans list
     * the columns read.
     *
     * @param query the query
     * @return the Result
     */
    PlanNode query(final FrostlakeParser.SelectStatementContext query) {
        final PlanNode read = queryPlan(query, new HashMap<String, FrostlakeParser.SelectStatementContext>());
        final List<String> items = new ArrayList<>();
        final List<PlanColumn> answered = read.getAnswered();
        if (answered == null) {
            final FrostlakeParser.SelectClauseContext select = query.selectOperand(0).selectClause();
            if (select != null) {
                for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
                    items.add(ParseTreeText.getOriginalText(item));
                }
            }
        } else if (!readsNothing(read)) {
            for (final PlanColumn column : answered) {
                column.markReads();
                if (!column.isConstantNull()) {
                    items.add(column.getText());
                }
            }
        }
        for (final PlanNode step : steps) {
            listReads(step);
        }
        listReads(read);
        return new PlanNode("Result", NONE, null, items).over(read);
    }

    /** Whether a query reads nothing: it is limited to no row, which the account plans as a Generator of none. */
    private static boolean readsNothing(final PlanNode read) {
        if (!"Limit".equals(read.getOperation()) && !"SortWithLimit".equals(read.getOperation())
                || read.getChildren().size() != 1) {
            return false;
        }
        final PlanNode under = read.getChildren().get(0);
        return "Generator".equals(under.getOperation()) && Long.valueOf(0).equals(under.getRows());
    }

    /**
     * Lists, on each scan of a plan that lists none yet, the columns of its table the statement reads, in the
     * table's order, and assigns no partition to a scan that reads none (live-verified). Where a name the plan does not
     * resolve leaves the columns read unknown, no scan lists them.
     */
    private void listReads(final PlanNode plan) {
        if (itemsWritten) {
            return;
        }
        for (final PlanExpressionText printer : printers) {
            if (printer.isUnresolved()) {
                return;
            }
        }
        final List<PlanNode> scans = new ArrayList<>();
        collectScans(plan, scans);
        for (final PlanNode scan : scans) {
            final Table table = scan.getExpressions().isEmpty() && resolvedScans.contains(scan) ? scannedTable(scan)
                : null;
            if (table == null) {
                continue;
            }
            for (final TableColumn column : table.getColumns()) {
                if (scan.getReadColumns().contains(column.getName())) {
                    scan.with(SqlIdentifiers.spellCanonical(column.getName()));
                }
            }
            // The columns a Sort's keys read lead a scan the Sort reads with no row limit, in the table's order too
            // (see PlanNode#readForSort).
            final List<String> sorted = new ArrayList<>();
            for (final TableColumn column : table.getColumns()) {
                if (scan.getSortColumns().contains(column.getName())) {
                    sorted.add(SqlIdentifiers.spellCanonical(column.getName()));
                }
            }
            for (int i = sorted.size() - 1; i >= 0 && !scan.getExpressions().isEmpty(); i--) {
                scan.first(sorted.get(i));
            }
            if (scan.getExpressions().isEmpty() && !scan.isReadUnlisted()) {
                scan.unread();
            }
        }
    }

    /**
     * A CREATE TABLE … AS SELECT's plan, and a materialized view's: a bare Result over the CreateTableAsSelect that
     * names the object, over what the query reads, whose own select list is no operator of the plan. A materialized
     * view's scans read each partition's name first (live-verified).
     *
     * @param created      the object, named in full
     * @param query        the query it is made from
     * @param materialized whether it is a materialized view
     * @return the Result
     */
    PlanNode created(final String created, final FrostlakeParser.SelectStatementContext query,
                     final boolean materialized) {
        final PlanNode write = new PlanNode("CreateTableAsSelect", NONE, null, Arrays.asList(created));
        for (final PlanNode read : query(query).getChildren()) {
            if (materialized) {
                final List<PlanNode> scans = new ArrayList<>();
                collectScans(read, scans);
                for (final PlanNode scan : scans) {
                    scan.first("METADATA$PARTITION_NAME");
                }
            }
            write.over(read);
        }
        return bareResult().over(write);
    }

    /**
     * The plan of a CALL of a procedure the statement defines for itself: a Result naming the call over an empty
     * ValuesClause (live-verified).
     *
     * @param call the call as the plan names it, {@code P()}
     * @return the Result
     */
    static PlanNode anonymousCall(final String call) {
        return new PlanNode("Result", NONE, null, Arrays.asList(call))
            .over(new PlanNode("ValuesClause", NONE, null, Arrays.asList("()")));
    }

    /**
     * The plan of a statement that reads nothing: a Result with no expressions.
     *
     * @return the Result
     */
    static PlanNode bareResult() {
        return new PlanNode("Result", NONE, null, NONE);
    }

    private static void collectScans(final PlanNode node, final List<PlanNode> into) {
        if ("TableScan".equals(node.getOperation())) {
            into.add(node);
        }
        for (final PlanNode child : node.getChildren()) {
            collectScans(child, into);
        }
    }

    /** The base table a scan reads, or null when it reads none the catalog holds. */
    private Table scannedTable(final PlanNode scan) {
        // A scan a Sort reads with no row limit lists its table twice (see PlanNode#readForSort).
        if (scan.getObjects().size() != (scan.isCountedTwice() ? 2 : 1)) {
            return null;
        }
        try {
            return executor.getCatalog().resolveTable(scan.getObjects().get(0));
        } catch (final RuntimeException unresolved) {
            return null;
        }
    }

    /** The name a scan's relation goes by in its plan: its alias, else its table's own name. */
    private static String relationName(final PlanNode scan) {
        if (scan.getAlias() != null) {
            return SqlIdentifiers.spellCanonical(scan.getAlias());
        }
        final String[] parts = QualifiedName.parse(scan.getObjects().get(0)).parts();
        return SqlIdentifiers.spellCanonical(parts[parts.length - 1]);
    }

    /**
     * The columns a planned FROM item answers: a table's, named by the relation, {@code ET.A}; a derived table's, a
     * view's or a common table expression's, as its query answers them and under the names a column list gives them.
     * Null for any other source, whose columns the plan does not read.
     */
    private List<PlanColumn> columnsOf(final PlanNode plan, final FrostlakeParser.TableReferenceContext reference) {
        List<PlanColumn> columns = null;
        if (plan.getAnswered() != null) {
            columns = new ArrayList<>(plan.getAnswered());
        } else if ("TableScan".equals(plan.getOperation())) {
            columns = scannedColumns(plan);
        }
        final FrostlakeParser.IdentifierListContext renamed = reference.identifierList();
        if (columns != null && renamed != null && renamed.identifier().size() == columns.size()) {
            for (int i = 0; i < columns.size(); i++) {
                columns.set(i, columns.get(i).named(ParseTreeText.getIdentifier(renamed.identifier(i))));
            }
        }
        return columns;
    }

    /** The columns a scan of a table the catalog holds answers, named by the relation, or null. */
    private List<PlanColumn> scannedColumns(final PlanNode plan) {
        final Table table = scannedTable(plan);
        if (table == null) {
            return null;
        }
        resolvedScans.add(plan);
        final List<PlanColumn> columns = new ArrayList<>();
        for (final TableColumn column : table.getColumns()) {
            columns.add(PlanColumn.scanned(column.getName(), relationName(plan) + "."
                + SqlIdentifiers.spellCanonical(column.getName()), column.getDataType(),
                new PlanRead(plan, column.getName())).storedIn(table, column.getName()));
        }
        return columns;
    }

    /**
     * Enters the relations of a FROM list into a SELECT's names, each awaiting its plan; a parenthesized group's own
     * relations stand in it.
     */
    private void awaitItems(final ParserRuleContext list, final PlanScope scope) {
        for (int i = 0; i < list.getChildCount(); i++) {
            final ParseTree child = list.getChild(i);
            if (child instanceof FrostlakeParser.TableReferenceContext) {
                awaitItem((FrostlakeParser.TableReferenceContext) child, scope);
            } else if (child instanceof FrostlakeParser.JoinClauseContext) {
                awaitItem(((FrostlakeParser.JoinClauseContext) child).tableReference(), scope);
            }
        }
    }

    private void awaitItem(final FrostlakeParser.TableReferenceContext reference, final PlanScope scope) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        if (source.tableReference() != null) {
            awaitItems(source, scope);
            return;
        }
        final String alias = aliasOf(reference);
        final String key;
        if (alias != null) {
            key = alias.toUpperCase(Locale.ROOT);
        } else if (source.tableQualifiedName() != null) {
            final String[] parts = QualifiedName.parse(ParseTreeText.getQualifiedName(source.tableQualifiedName()))
                .parts();
            key = parts[parts.length - 1].toUpperCase(Locale.ROOT);
        } else {
            key = "";
        }
        final PlanFromItem item = new PlanFromItem(key);
        scope.add(item);
        pending.put(reference, item);
    }

    /**
     * The columns a SELECT answers, its select list printed in its names: an expression as the plan spells it, a star
     * as the columns it stands for, less what an EXCLUDE names and under what a RENAME names them. An item the plan
     * cannot resolve keeps its written text.
     */
    private List<PlanColumn> selected(final FrostlakeParser.SelectClauseContext select, final PlanSelect state) {
        final List<PlanColumn> columns = new ArrayList<>();
        handlerCalls.clear();
        for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
            if (item instanceof FrostlakeParser.ExprItemContext) {
                columns.add(itemColumn((FrostlakeParser.ExprItemContext) item, state));
                continue;
            }
            final List<PlanColumn> starred = starred(item, state.getScope());
            if (starred != null && state.getScope().isNulled()) {
                for (final PlanColumn column : starred) {
                    columns.add(new PlanColumn(column.getName(), "null", column.getType(),
                        Collections.<PlanRead>emptyList(), Collections.<String>emptyList(), true));
                }
            } else if (starred != null) {
                columns.addAll(starred);
            } else {
                columns.add(writtenColumn(item, null));
            }
        }
        state.getScope().select(columns);
        state.calls(handlerCalls);
        return columns;
    }

    private PlanColumn itemColumn(final FrostlakeParser.ExprItemContext item, final PlanSelect state) {
        String alias = null;
        if (item.aliasName() != null) {
            alias = ParseTreeText.getIdentifier(item.aliasName());
        } else if (item.identifier() != null) {
            alias = ParseTreeText.getIdentifier(item.identifier());
        } else if (item.bareAliasWord() != null) {
            alias = item.bareAliasWord().getText().toUpperCase(Locale.ROOT);
        }
        final Expression expression = parsed(item.booleanExpr());
        if (expression == null) {
            return writtenColumn(item, alias);
        }
        final PlanExpressionText printer = printer(state.getScope());
        final String text = placedSpelling(printer, expression, item.booleanExpr());
        state.collect(printer);
        String name = alias;
        DataType type = null;
        if (expression instanceof ColumnReferenceExpression) {
            final PlanColumn column = state.getScope().resolve((ColumnReferenceExpression) expression);
            name = name != null ? name : ((ColumnReferenceExpression) expression).getColumnName();
            type = column == null ? null : column.getType();
        } else if (printer.decimalsOf(expression) != null) {
            // An exact number's decimals decide how a read of the column is spelled: AVG of a whole number is
            // SCALED_ROUND_INT_DIVIDE over a view's column of one too (live-verified).
            type = new NumericType("NUMBER", 38, printer.decimalsOf(expression).intValue());
        }
        // A column read as null is the bare NULL too (see PlanScope#nullColumns).
        final PlanColumn column = new PlanColumn(name, text, type, printer.getReads(), printer.getWindows(),
            expression instanceof LiteralExpression && ((LiteralExpression) expression).getType() == LiteralType.NULL
                || expression instanceof ColumnReferenceExpression && "null".equals(text));
        if (printer.isConstant(expression)) {
            column.markConstant();
        }
        return printer.isCompound(expression) && !enclosed(text) ? column.markCompound() : column;
    }

    /** Whether a text stands whole in one pair of parentheses, as {@code (A + 1)} does and {@code (A) + 1} not. */
    private static boolean enclosed(final String text) {
        if (!text.startsWith("(") || !text.endsWith(")")) {
            return false;
        }
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0 && i < text.length() - 1) {
                    return false;
                }
            }
        }
        return depth == 0;
    }

    private PlanColumn writtenColumn(final FrostlakeParser.SelectItemContext item, final String name) {
        itemsWritten = true;
        return new PlanColumn(name, ParseTreeText.getOriginalText(item), null, Collections.<PlanRead>emptyList(),
            Collections.<String>emptyList(), false);
    }

    /**
     * The columns a star item stands for: every relation's, or the one its qualifier names, less those its EXCLUDE
     * names and under the names its RENAME gives. Null for an item that is no star, for a star over a relation whose
     * columns the plan does not read, and for one an ILIKE or a REPLACE shapes, which keep their written text.
     */
    private static List<PlanColumn> starred(final FrostlakeParser.SelectItemContext item, final PlanScope scope) {
        final List<FrostlakeParser.StarModifierContext> modifiers;
        final List<PlanFromItem> relations = new ArrayList<>();
        if (item instanceof FrostlakeParser.StarItemContext) {
            modifiers = ((FrostlakeParser.StarItemContext) item).starModifier();
            relations.addAll(scope.getItems());
        } else if (item instanceof FrostlakeParser.QualifiedStarItemContext) {
            final FrostlakeParser.QualifiedStarItemContext qualified = (FrostlakeParser.QualifiedStarItemContext) item;
            final String[] parts = ParseTreeText.qualifiedNameParts(qualified.starQualifiedName());
            final PlanFromItem relation = scope.item(parts[parts.length - 1]);
            if (relation == null) {
                return null;
            }
            modifiers = qualified.starModifier();
            relations.add(relation);
        } else {
            return null;
        }
        final Set<String> excluded = new LinkedHashSet<>();
        final Map<String, String> renamed = new HashMap<>();
        for (final FrostlakeParser.StarModifierContext modifier : modifiers) {
            if (modifier.ILIKE() != null || modifier.REPLACE() != null) {
                return null;
            }
            for (final FrostlakeParser.ExcludedColumnContext column : modifier.excludedColumn()) {
                if (column.identifier() != null) {
                    excluded.add(ParseTreeText.getIdentifier(column.identifier()));
                }
            }
            for (final FrostlakeParser.StarRenameItemContext rename : modifier.starRenameItem()) {
                renamed.put(ParseTreeText.getIdentifier(rename.identifier(0)),
                    ParseTreeText.getIdentifier(rename.identifier(1)));
            }
        }
        final List<PlanColumn> columns = new ArrayList<>();
        for (final PlanFromItem relation : relations) {
            if (relation.getColumns() == null) {
                return null;
            }
            for (final PlanColumn column : relation.getColumns()) {
                if (!excluded.contains(column.getName())) {
                    final String name = renamed.get(column.getName());
                    columns.add(name == null ? column : column.named(name));
                }
            }
        }
        return columns;
    }

    /** An expression's tree read as an expression; null where it cannot be. */
    private static Expression parsed(final ParserRuleContext tree) {
        try {
            return ExpressionEvaluator.parse(ParseTreeText.getOriginalText(tree));
        } catch (final RuntimeException unreadable) {
            return null;
        }
    }

    private PlanExpressionText printer(final PlanScope scope) {
        final PlanExpressionText printer = new PlanExpressionText(scope, executor.getFunctionRegistry(),
            identifierCalls(), constants());
        printers.add(printer);
        return printer;
    }

    /** The constant parts of a plan's expressions, folded as the account folds them (see PlanConstantFold). */
    private PlanConstants constants() {
        return new PlanConstants() {
            @Override
            public String folded(final Expression expression) {
                return PlanConstantFold.folded(executor, expression);
            }

            @Override
            public InlinedFunctionBody inlined(final FunctionCallExpression call) {
                return PlanConstantFold.inlined(executor, call);
            }

            @Override
            public Expression inlinedItem(final SubqueryExpression subquery) {
                return PlanConstantFold.inlinedItem(executor, subquery);
            }

            @Override
            public ExternalFunctionCall external(final FunctionCallExpression call) {
                final ExternalFunctionCall external = PlanConstantFold.external(executor, call);
                if (external != null && external.getHandler() != null) {
                    handlerCalls.add(external.getHandler());
                }
                return external;
            }

            @Override
            public BigInteger[] storedRange(final PlanColumn column) {
                if (column.getStoredTable() == null || column.getStoredColumn() == null) {
                    return null;
                }
                final Long held = executor.baseTableRowCount(column.getStoredTable());
                if (held != null && held.longValue() > MOST_WEIGHED_ROWS) {
                    return null;
                }
                return storedValues().wholeRange(column.getStoredTable(), column.getStoredColumn());
            }
        };
    }

    /** A call of a procedure's SYSTEM$REFERENCE token as the plan writes it (see ProcedureTokenCalls). */
    private IdentifierCallText identifierCalls() {
        return new IdentifierCallText() {
            @Override
            public String spell(final FunctionCallExpression call) {
                final Object name;
                try {
                    name = new ExpressionEvaluator(null, executor.getFunctionRegistry(), executor.getCatalog(),
                        executor).evaluate(call.getNameExpression(), null);
                } catch (final RuntimeException unresolved) {
                    return null;
                }
                return name == null ? null
                    : ProcedureTokenCalls.planText(executor, name.toString(), call.getArguments().size());
            }

            @Override
            public void requireArguments(final FunctionCallExpression call, final List<String> argumentTexts) {
                final Object name;
                try {
                    name = new ExpressionEvaluator(null, executor.getFunctionRegistry(), executor.getCatalog(),
                        executor).evaluate(call.getNameExpression(), null);
                } catch (final RuntimeException unresolved) {
                    return;
                }
                if (name != null) {
                    ProcedureTokenCalls.requirePlannedArguments(executor, name.toString(), call, argumentTexts);
                }
            }
        };
    }

    /**
     * An expression's plan text, spelled with its tree's place in the statement as the origin of its fragment, so a
     * call the plan refuses is refused where it is written.
     */
    private static String placedSpelling(final PlanExpressionText printer, final Expression expression,
                                         final ParserRuleContext tree) {
        final SourcePosition displaced = ExpressionSource.begin(new SourcePosition(tree.getStart().getLine(),
            tree.getStart().getCharPositionInLine()));
        try {
            return printer.spell(expression);
        } finally {
            ExpressionSource.end(displaced);
        }
    }

    /** {@link #placedSpelling} for a condition's conjuncts. */
    private static List<String> placedConjuncts(final PlanExpressionText printer, final Expression expression,
                                                final ParserRuleContext tree) {
        final SourcePosition displaced = ExpressionSource.begin(new SourcePosition(tree.getStart().getLine(),
            tree.getStart().getCharPositionInLine()));
        try {
            return printer.conjuncts(expression);
        } finally {
            ExpressionSource.end(displaced);
        }
    }

    /**
     * An expression of a SELECT as the plan spells it, the columns it reads recorded on their scans — those a nested
     * query reads of the SELECT's relations included — and its aggregates and windows gathered.
     */
    private String text(final ParserRuleContext tree, final PlanSelect state) {
        final Expression expression = parsed(tree);
        if (expression == null) {
            return ParseTreeText.getOriginalText(tree);
        }
        final PlanExpressionText printer = printer(state.getScope());
        final String text = placedSpelling(printer, expression, tree);
        state.collect(printer);
        markReads(printer.getReads());
        markCorrelated(tree, state.getScope());
        return text;
    }

    /**
     * Conditions as the plan spells them, one text each; a BETWEEN is the two comparisons it stands for, each a
     * condition of its own. What counts a subquery's rows stands first, then what tests a step's answer.
     */
    private List<String> texts(final List<FrostlakeParser.BooleanExprContext> conditions, final PlanSelect state) {
        final List<String> texts = new ArrayList<>();
        for (final FrostlakeParser.BooleanExprContext condition : conditions) {
            if (ROWS_COUNTED.equals(stepTests.get(condition))) {
                texts.add(ROWS_COUNTED);
            }
        }
        for (final FrostlakeParser.BooleanExprContext condition : conditions) {
            if (stepTests.containsKey(condition) && !ROWS_COUNTED.equals(stepTests.get(condition))) {
                texts.add(stepTests.get(condition));
            }
        }
        for (final FrostlakeParser.BooleanExprContext condition : conditions) {
            if (stepTests.containsKey(condition)) {
                continue;
            }
            final Expression expression = parsed(condition);
            if (expression == null) {
                texts.add(ParseTreeText.getOriginalText(condition));
                continue;
            }
            final PlanExpressionText printer = printer(state.getScope());
            texts.addAll(placedConjuncts(printer, expression, condition));
            state.collect(printer);
            markReads(printer.getReads());
            markCorrelated(condition, state.getScope());
        }
        return texts;
    }

    private static void markReads(final List<PlanRead> reads) {
        for (final PlanRead read : reads) {
            read.mark();
        }
    }

    /**
     * Records the columns a nested query of a tree reads of a SELECT's relations by naming them with their
     * qualifier, as a correlated condition does.
     */
    private static void markCorrelated(final ParseTree tree, final PlanScope scope) {
        if (tree instanceof FrostlakeParser.SelectStatementContext) {
            final Set<String> own = new HashSet<>();
            ownRelations(tree, own);
            correlatedReads(tree, scope, own);
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            markCorrelated(tree.getChild(i), scope);
        }
    }

    private static void ownRelations(final ParseTree tree, final Set<String> into) {
        if (tree instanceof FrostlakeParser.TableReferenceContext) {
            final FrostlakeParser.TableReferenceContext reference = (FrostlakeParser.TableReferenceContext) tree;
            final String alias = aliasOf(reference);
            if (alias != null) {
                into.add(alias.toUpperCase(Locale.ROOT));
            } else if (reference.tableSource().tableQualifiedName() != null) {
                final String[] parts = QualifiedName.parse(ParseTreeText.getQualifiedName(
                    reference.tableSource().tableQualifiedName())).parts();
                into.add(parts[parts.length - 1].toUpperCase(Locale.ROOT));
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            ownRelations(tree.getChild(i), into);
        }
    }

    private static void correlatedReads(final ParseTree tree, final PlanScope scope, final Set<String> own) {
        if (tree instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) tree).qualifiedName());
            if (parts.length >= 2 && !own.contains(parts[parts.length - 2].toUpperCase(Locale.ROOT))) {
                final PlanFromItem item = scope.item(parts[parts.length - 2]);
                final PlanColumn column = item == null ? null : item.column(parts[parts.length - 1]);
                if (column != null) {
                    column.markReads();
                }
            }
            return;
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            correlatedReads(tree.getChild(i), scope, own);
        }
    }

    /** The position a key written as a whole number names, counted from one; null for any other key. */
    private static Integer positionOf(final ParserRuleContext key) {
        final Expression expression = parsed(key);
        if (!(expression instanceof LiteralExpression)
                || ((LiteralExpression) expression).getType() != LiteralType.INTEGER
                || !(((LiteralExpression) expression).getValue() instanceof Number)) {
            return null;
        }
        final long position = ((Number) ((LiteralExpression) expression).getValue()).longValue();
        return position < 1 || position > Integer.MAX_VALUE ? null : Integer.valueOf((int) position);
    }

    /**
     * A DML statement's plan: a Result naming the counts the statement answers, over the write, over what it reads.
     *
     * @param dml the statement
     * @return the Result
     */
    PlanNode dml(final FrostlakeParser.DmlStatementContext dml) {
        final Map<String, FrostlakeParser.SelectStatementContext> none = new HashMap<>();
        if (dml.insertStatement() != null) {
            final FrostlakeParser.InsertStatementContext insert = dml.insertStatement();
            final PlanNode write = new PlanNode("Insert",
                Arrays.asList(qualified(executor.resolveObjectName(insert.objectName()))), null, NONE);
            write.over(insert.valueTupleList() != null ? values(insert.valueTupleList())
                : queryPlan(insert.selectStatement(), none));
            return counted(Arrays.asList("number of rows inserted")).over(write);
        }
        if (dml.multiTableInsertStatement() != null) {
            return severalInserts(dml.multiTableInsertStatement(), none);
        }
        if (dml.updateStatement() != null) {
            final FrostlakeParser.UpdateStatementContext update = dml.updateStatement();
            final String target = qualified(executor.resolveObjectName(update.objectName()));
            return counted(Arrays.asList("number of rows updated", "number of multi-joined rows updated"))
                .over(new PlanNode("Update", Arrays.asList(target), null, NONE)
                    .over(read(target, update, update.identifier(), update.whereClause(), false, none)));
        }
        if (dml.deleteStatement() != null) {
            final FrostlakeParser.DeleteStatementContext delete = dml.deleteStatement();
            final String target = qualified(executor.resolveObjectName(delete.objectName()));
            return counted(Arrays.asList("number of rows deleted"))
                .over(new PlanNode("Delete", Arrays.asList(target), null, NONE)
                    .over(read(target, delete, delete.identifier(), delete.whereClause(), true, none)));
        }
        if (dml.mergeStatement() != null) {
            return merged(dml.mergeStatement(), none);
        }
        return copied(dml.copyIntoStatement(), none);
    }

    /**
     * What a query reads: its operands as its set operators join them, then a Sort for an ORDER BY, a Limit for a
     * LIMIT, a FETCH or a TOP, and one SortWithLimit for both. A query with no FROM is neither sorted nor limited, and
     * a Sort over what is sorted already replaces that Sort.
     */
    private PlanNode queryPlan(final FrostlakeParser.SelectStatementContext query,
                               final Map<String, FrostlakeParser.SelectStatementContext> outer) {
        final Map<String, FrostlakeParser.SelectStatementContext> named = new HashMap<>(outer);
        if (query.withClause() != null) {
            for (final FrostlakeParser.CteDefinitionContext cte : query.withClause().cteDefinition()) {
                named.put(cte.nameStartPart().getText().toUpperCase(Locale.ROOT), cte.selectStatement());
            }
        }
        final FrostlakeParser.SelectClauseContext only =
            query.selectOperand().size() == 1 ? query.selectOperand(0).selectClause() : null;
        final Long constantRows = only == null || only.FROM() == null ? null : constantRows(query, only);
        if (constantRows != null) {
            constantReads.put(only, constantRows);
        }
        final PlanNode plan = setPlan(query, named);
        if (constantRows != null) {
            // The Generator holds the rows the LIMIT keeps, and rows of constants are sorted by nothing.
            return plan;
        }
        if (only != null && only.FROM() == null && !limitsRow(query, only, plan)) {
            return plan;
        }
        final boolean limited = query.limitClause() != null || query.fetchClause() != null
            || only != null && only.topClause() != null;
        final Long count = limited ? limitOf(query, only) : null;
        final Long kept = limited ? keptRows(count, plan) : null;
        final List<String> limits = limited ? limitTexts(count, offsetOf(query)) : NONE;
        // A query limited to no row reads nothing, a Generator of none (live-verified).
        final boolean empty = count != null && count.longValue() == 0;
        // A select that reads no row, a condition being false, is sorted by nothing (live-verified).
        if (query.orderByClause() != null && !(only != null && !limited && readsNoRow(plan))) {
            final PlanNode sorted = "Sort".equals(plan.getOperation()) ? plan.getChildren().get(0) : plan;
            final List<String> keys = sortKeys(query.orderByClause(), only, plan.getAnswered());
            final List<String> texts = new ArrayList<>();
            if (limited) {
                texts.add("sortKey: [" + String.join(", ", keys) + "]");
                texts.addAll(limits);
            } else {
                texts.addAll(keys);
            }
            if (sorted.isScan()) {
                if (limited) {
                    sorted.readOnce();
                } else {
                    sorted.readForSort(sortKeyColumns(query.orderByClause(), only, sorted));
                }
            }
            return new PlanNode(limited ? "SortWithLimit" : "Sort", NONE, null, texts)
                .over(empty ? nothingRead() : sorted).named(plan.getNames()).holding(kept)
                .answering(plan.getAnswered());
        }
        return limited ? new PlanNode("Limit", NONE, null, limits).over(empty ? nothingRead() : plan)
            .named(plan.getNames()).holding(kept).answering(plan.getAnswered()) : plan;
    }

    /**
     * The columns of a scan that an ORDER BY's keys read, in the order the scan reads them: a key's own columns, the
     * select item a position names and the item an alias names.
     */
    private static List<String> sortKeyColumns(final FrostlakeParser.OrderByClauseContext orderBy,
                                               final FrostlakeParser.SelectClauseContext only, final PlanNode scan) {
        final Set<String> named = new HashSet<>();
        for (final FrostlakeParser.OrderItemContext item : orderBy.orderItem()) {
            final ParseTree key = keyItem(item.booleanExpr(), only);
            collectColumns(key, named);
        }
        final List<String> columns = new ArrayList<>();
        for (final String read : scan.getReadColumns()) {
            if (named.contains(read)) {
                columns.add(read);
            }
        }
        return columns;
    }

    /** What an ORDER BY key reads: the select item a position or an alias names, else the key itself. */
    private static ParseTree keyItem(final FrostlakeParser.BooleanExprContext key,
                                     final FrostlakeParser.SelectClauseContext only) {
        if (only == null || only.selectList() == null) {
            return key;
        }
        final List<FrostlakeParser.SelectItemContext> items = only.selectList().selectItem();
        final FrostlakeParser.ExpressionContext value = key instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) key).expression() : null;
        if (value instanceof FrostlakeParser.LiteralExprContext
                && ((FrostlakeParser.LiteralExprContext) value).literal().INTEGER_LITERAL() != null) {
            final int position = Integer.parseInt(
                ((FrostlakeParser.LiteralExprContext) value).literal().INTEGER_LITERAL().getText());
            return position >= 1 && position <= items.size() ? items.get(position - 1) : key;
        }
        if (value instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) value).qualifiedName());
            for (final FrostlakeParser.SelectItemContext item : items) {
                final String alias = SelectItemAccessors.getItemAlias(item);
                if (parts.length == 1 && parts[0].equals(alias)) {
                    return item;
                }
            }
        }
        return key;
    }

    /** The columns a parse tree names, each by the canonical last part of its name. */
    private static void collectColumns(final ParseTree node, final Set<String> into) {
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            into.add(parts[parts.length - 1]);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectColumns(node.getChild(i), into);
        }
    }

    /**
     * The keys of an ORDER BY as a Sort lists them, each with its direction and its NULLS placement: a position as
     * the select item it names, any other key as the plan spells it, an alias read as its item. The ORDER BY of a set
     * operation names the columns the operation answers.
     */
    private List<String> sortKeys(final FrostlakeParser.OrderByClauseContext orderBy,
                                  final FrostlakeParser.SelectClauseContext only, final List<PlanColumn> answered) {
        PlanSelect state = only == null ? null : selects.get(only);
        if (state == null) {
            final PlanScope scope = new PlanScope(null);
            scope.select(answered == null ? Collections.<PlanColumn>emptyList() : answered);
            state = new PlanSelect(scope);
        }
        final List<String> keys = new ArrayList<>();
        if (orderBy.allWord != null) {
            final Boolean nullsFirst = orderBy.NULLS() == null ? null : Boolean.valueOf(orderBy.FIRST() != null);
            for (final PlanColumn column : state.getScope().getSelected()) {
                column.markReads();
                keys.add(PlanExpressionText.sortKey(column.getText(), orderBy.DESC() == null, nullsFirst));
            }
        } else {
            for (final FrostlakeParser.OrderItemContext item : orderBy.orderItem()) {
                final Integer position = positionOf(item.booleanExpr());
                final PlanColumn column = position == null ? null : state.getScope().selectedAt(position.intValue());
                final String text;
                if (column != null) {
                    column.markReads();
                    text = column.getText();
                } else {
                    text = text(item.booleanExpr(), state);
                }
                keys.add(PlanExpressionText.sortKey(text, item.DESC() == null,
                    item.NULLS() == null ? null : Boolean.valueOf(item.FIRST() != null)));
            }
        }
        state.render();
        return keys;
    }

    /** What a Limit lists: its row count and its offset, each where it is written as a number. */
    private static List<String> limitTexts(final Long count, final Long offset) {
        final List<String> texts = new ArrayList<>();
        if (count != null) {
            texts.add("rowCount: " + count);
        }
        if (offset != null) {
            texts.add("offset: " + offset);
        }
        return texts;
    }

    /** The rows an OFFSET skips when it is written as a number; null otherwise. */
    private static Long offsetOf(final FrostlakeParser.SelectStatementContext query) {
        final ParserRuleContext clause = query.limitClause() != null ? query.limitClause() : query.fetchClause();
        if (clause == null) {
            return null;
        }
        for (int i = 0; i + 1 < clause.getChildCount(); i++) {
            final ParseTree child = clause.getChild(i);
            if (child instanceof TerminalNode
                    && ((TerminalNode) child).getSymbol().getType() == FrostlakeParser.OFFSET) {
                return numberOf(clause.getChild(i + 1));
            }
        }
        return null;
    }

    /**
     * Whether a select with no FROM keeps a Limit over what it reads: a LIMIT (or TOP or FETCH) of some rows, no ORDER
     * BY, over an empty ValuesClause (live-verified); over a Generator of one row the account plans none.
     */
    private static boolean limitsRow(final FrostlakeParser.SelectStatementContext query,
                                     final FrostlakeParser.SelectClauseContext only, final PlanNode plan) {
        if (query.orderByClause() != null
                || query.limitClause() == null && query.fetchClause() == null && only.topClause() == null) {
            return false;
        }
        final Long count = limitOf(query, only);
        if (count != null && count.longValue() == 0) {
            return false;
        }
        PlanNode read = plan;
        while (read.getChildren().size() == 1) {
            read = read.getChildren().get(0);
        }
        return read.getChildren().isEmpty() && "ValuesClause".equals(read.getOperation())
            && Arrays.asList("()").equals(read.getExpressions());
    }

    /** Whether a plan is a Generator of no rows. */
    private static boolean readsNoRow(final PlanNode plan) {
        return "Generator".equals(plan.getOperation()) && Long.valueOf(0).equals(plan.getRows());
    }

    /** What a query limited to no row reads: a Generator of none. */
    private static PlanNode nothingRead() {
        return new PlanNode("Generator", NONE, null, Arrays.asList("0")).holding(Long.valueOf(0));
    }

    /** The rows a LIMIT, a FETCH or a TOP asks for when it is written as a number; null otherwise. */
    private static Long limitOf(final FrostlakeParser.SelectStatementContext query,
                                final FrostlakeParser.SelectClauseContext only) {
        ParseTree count = null;
        if (query.limitClause() != null) {
            count = query.limitClause().getChild(1);
        } else if (query.fetchClause() != null) {
            final FrostlakeParser.FetchClauseContext fetch = query.fetchClause();
            boolean fetching = false;
            for (int i = 0; i < fetch.getChildCount() && count == null; i++) {
                final ParseTree child = fetch.getChild(i);
                if (child == fetch.FETCH()) {
                    fetching = true;
                } else if (fetching && child != fetch.FIRST() && child != fetch.NEXT()) {
                    count = child;
                }
            }
        } else if (only != null && only.topClause() != null) {
            count = only.topClause().INTEGER_LITERAL();
        }
        return numberOf(count);
    }

    private static Long numberOf(final ParseTree written) {
        if (!(written instanceof TerminalNode)
                || ((TerminalNode) written).getSymbol().getType() != FrostlakeParser.INTEGER_LITERAL) {
            return null;
        }
        try {
            return Long.valueOf(written.getText());
        } catch (final NumberFormatException beyond) {
            return null;
        }
    }

    /** The rows a limit keeps of a plan's: the fewer of the two, as far as they are known. */
    private static Long keptRows(final Long limit, final PlanNode plan) {
        final Long rows = rowsOf(plan);
        if (limit == null || rows == null) {
            return limit == null ? rows : limit;
        }
        return Long.valueOf(Math.min(limit.longValue(), rows.longValue()));
    }

    /**
     * A query's operands under its set operators. INTERSECT joins its two operands first; the other operators are read
     * from the left, a run of UNION ALL, or of UNION, as one operator over all its operands.
     */
    private PlanNode setPlan(final FrostlakeParser.SelectStatementContext query,
                             final Map<String, FrostlakeParser.SelectStatementContext> named) {
        final List<FrostlakeParser.SelectOperandContext> operands = query.selectOperand();
        final List<FrostlakeParser.SetOperatorContext> operators = query.setOperator();
        final boolean several = operands.size() > 1;
        final List<PlanNode> terms = new ArrayList<>();
        final List<FrostlakeParser.SetOperatorContext> between = new ArrayList<>();
        PlanNode term = setOperandPlan(operands.get(0), named, several, !operators.isEmpty()
            && operators.get(0).UNION() == null);
        for (int i = 0; i < operators.size(); i++) {
            final PlanNode next = setOperandPlan(operands.get(i + 1), named, true, operators.get(i).UNION() == null
                || i + 1 < operators.size() && operators.get(i + 1).UNION() == null);
            if (operators.get(i).INTERSECT() != null) {
                term = intersected(term, next);
            } else {
                terms.add(term);
                between.add(operators.get(i));
                term = next;
            }
        }
        terms.add(term);
        List<PlanNode> run = new ArrayList<>();
        run.add(terms.get(0));
        boolean all = false;
        boolean distinct = false;
        for (int i = 0; i < between.size(); i++) {
            final FrostlakeParser.SetOperatorContext operator = between.get(i);
            final PlanNode next = terms.get(i + 1);
            final boolean union = operator.UNION() != null;
            final boolean keepsAll = union && operator.ALL() != null;
            if (union && (keepsAll ? all : distinct)) {
                run.add(next);
                continue;
            }
            final PlanNode before = united(run, all, distinct);
            run = new ArrayList<>();
            if (union) {
                run.add(before);
                run.add(next);
            } else {
                run.add(excepted(before, next));
            }
            all = keepsAll;
            distinct = union && !keepsAll;
        }
        return united(run, all, distinct);
    }

    /**
     * An operand of a set operation, whose columns an INTERSECT or an EXCEPT beside it names as they stand even where
     * the operand reads no row.
     */
    private PlanNode setOperandPlan(final FrostlakeParser.SelectOperandContext operand,
                                    final Map<String, FrostlakeParser.SelectStatementContext> named,
                                    final boolean several, final boolean namesColumns) {
        final boolean before = namesUnread;
        namesUnread = namesColumns;
        try {
            return operandPlan(operand, named, several);
        } finally {
            namesUnread = before;
        }
    }

    /**
     * A run of operands under one union: as they are for UNION ALL, under an Aggregate for UNION. The union answers
     * each column over its operands, {@code UNION_ALL(ET.A, EU.A)}, which a UNION's Aggregate groups by
     * (live-verified).
     */
    private static PlanNode united(final List<PlanNode> run, final boolean all, final boolean distinct) {
        if (run.size() == 1 || !all && !distinct) {
            return run.get(0);
        }
        // An operand that reads no row is left out, and the union with it where one operand is left, which a UNION
        // aggregates all the same; of operands that all read none, one is left as it is.
        final List<PlanNode> reading = new ArrayList<>();
        for (final PlanNode operand : run) {
            if (!readsNoRow(operand)) {
                reading.add(operand);
            }
        }
        if (reading.isEmpty()) {
            return run.get(0);
        }
        if (reading.size() < run.size()) {
            final PlanNode left = united(reading, all, distinct);
            final List<PlanColumn> columns = namedAs(left.getAnswered(), run.get(0).getAnswered());
            return (distinct && reading.size() == 1 ? grouped(columns, left) : left).answering(columns);
        }
        final List<PlanColumn> answered = unionColumns(run);
        final PlanNode union = operator("UnionAll");
        for (final PlanNode operand : run) {
            final boolean aggregated = distinct && run.size() > 2 && !"Aggregate".equals(operand.getOperation());
            union.over(aggregated ? grouped(operand.getAnswered(), operand) : operand);
        }
        return (distinct ? grouped(answered, union) : union).answering(answered);
    }

    /** Columns under the names of others, a union's being those of its first operand; as they are where unknown. */
    private static List<PlanColumn> namedAs(final List<PlanColumn> columns, final List<PlanColumn> names) {
        if (columns == null || names == null || columns.size() != names.size()) {
            return columns;
        }
        final List<PlanColumn> renamed = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            final PlanColumn column = columns.get(i).named(names.get(i).getName());
            renamed.add(columns.get(i).isConstant() ? column.markConstant() : column);
        }
        return renamed;
    }

    /** The columns a union answers, each over its operands'; null where an operand's are not known. */
    private static List<PlanColumn> unionColumns(final List<PlanNode> run) {
        final List<PlanColumn> first = run.get(0).getAnswered();
        for (final PlanNode operand : run) {
            if (operand.getAnswered() == null || first == null || operand.getAnswered().size() != first.size()) {
                return null;
            }
        }
        final List<PlanColumn> columns = new ArrayList<>();
        for (int i = 0; i < first.size(); i++) {
            final List<String> texts = new ArrayList<>();
            final List<PlanRead> reads = new ArrayList<>();
            for (final PlanNode operand : run) {
                texts.add(operand.getAnswered().get(i).getText());
                reads.addAll(operand.getAnswered().get(i).getReads());
            }
            columns.add(new PlanColumn(first.get(i).getName(), "UNION_ALL(" + String.join(", ", texts) + ")",
                first.get(i).getType(), reads, Collections.<String>emptyList(), false));
        }
        return columns;
    }

    /** An Aggregate over a plan that groups by the given columns, as a set operation's aggregates do. */
    private static PlanNode grouped(final List<PlanColumn> keys, final PlanNode plan) {
        final PlanNode aggregate = operator("Aggregate").over(plan);
        if (keys != null && !keys.isEmpty()) {
            final List<String> texts = new ArrayList<>();
            for (final PlanColumn key : keys) {
                key.markReads();
                texts.add(key.getText());
            }
            aggregate.with("groupKeys: [" + String.join(", ", texts) + "]");
        }
        return aggregate;
    }

    /** What the join of two set operands lists: each column of the first equal to the second's. */
    private static List<String> operandKeys(final PlanNode first, final PlanNode second) {
        final List<PlanColumn> one = first.getAnswered();
        final List<PlanColumn> other = second.getAnswered();
        if (one == null || other == null || one.size() != other.size() || one.isEmpty()) {
            return NONE;
        }
        final StringBuilder keys = new StringBuilder();
        for (int i = 0; i < one.size(); i++) {
            keys.append(i > 0 ? " AND " : "").append('(').append(one.get(i).getText()).append(" = ")
                .append(other.get(i).getText()).append(')');
        }
        return Collections.singletonList("joinKey: " + keys);
    }

    /**
     * INTERSECT: a SemiJoin of the two operands, each aggregated, the one that holds fewer rows first; a Generator of
     * no rows where an operand reads none.
     */
    private static PlanNode intersected(final PlanNode left, final PlanNode right) {
        if (readsNoRow(left) || readsNoRow(right)) {
            return nothingRead().answering(left.getAnswered());
        }
        final boolean leftFirst = holdsFewer(left, right);
        final PlanNode first = leftFirst ? left : right;
        final PlanNode second = leftFirst ? right : left;
        final List<String> keys = operandKeys(first, second);
        return grouped(left.getAnswered(), grouped(left.getAnswered(), operator("SemiJoin").expressed(keys)
            .over(grouped(first.getAnswered(), first))
            .over(grouped(second.getAnswered(), joinFiltered(second, keys))))).answering(left.getAnswered());
    }

    /** EXCEPT: an AntiJoin of the two operands, each aggregated, the one that holds fewer rows first. */
    private static PlanNode excepted(final PlanNode kept, final PlanNode taken) {
        final PlanNode join = operator("AntiJoin");
        if (holdsFewer(kept, taken)) {
            final List<String> keys = operandKeys(kept, taken);
            join.expressed(keys).over(grouped(kept.getAnswered(), kept))
                .over(grouped(taken.getAnswered(), joinFiltered(taken, keys)));
        } else {
            join.expressed(operandKeys(taken, kept)).over(grouped(taken.getAnswered(), taken))
                .over(grouped(kept.getAnswered(), kept));
        }
        return grouped(kept.getAnswered(), grouped(kept.getAnswered(), join)).answering(kept.getAnswered());
    }

    /**
     * What one SELECT reads: its FROM list, a Filter for what its WHERE holds beyond the conditions that join the
     * list, an Aggregate, a Filter for a HAVING, a WindowFunction and a Filter for a QUALIFY. A SELECT with no FROM
     * reads a Generator of one row, or an empty ValuesClause where it calls a procedure's token. The operators list
     * what they compute, and the plan answers the select list.
     */
    private PlanNode operandPlan(final FrostlakeParser.SelectOperandContext operand,
                                 final Map<String, FrostlakeParser.SelectStatementContext> named,
                                 final boolean several) {
        if (operand.selectStatement() != null) {
            return queryPlan(operand.selectStatement(), named);
        }
        final boolean namesColumns = namesUnread;
        namesUnread = false;
        final FrostlakeParser.SelectClauseContext select = operand.selectClause();
        final PlanSelect state = new PlanSelect(new PlanScope(null));
        selects.put(select, state);
        // A sequence read is a Getnextval of its own under the Result, over the rows the FROM and the WHERE leave, or
        // over an empty ValuesClause in place of the Generator a select with no FROM reads (live-verified).
        // A WHERE that reads one is a Filter over the Getnextvals, its reads named after the select list's.
        final List<String> sequences = new ArrayList<>();
        sequenceReads(select.selectList(), sequences);
        final List<String> filteredSequences = new ArrayList<>();
        if (select.whereClause() != null) {
            sequenceReads(select.whereClause(), filteredSequences);
        }
        if (select.tableExpression() != null) {
            sequences.removeAll(drawnNames(select.tableExpression()));
            filteredSequences.removeAll(drawnNames(select.tableExpression()));
        }
        final List<String> allSequences = new ArrayList<>(sequences);
        allSequences.addAll(filteredSequences);
        state.getScope().readSequences(allSequences);
        final boolean fromless = select.FROM() == null;
        if (fromless && !filteredSequences.isEmpty()) {
            return sequenceFilterPlan(select, state, allSequences);
        }
        if (fromless && !sequences.isEmpty()) {
            return nextvals(sequences, new PlanNode("ValuesClause", NONE, null, Arrays.asList("()")))
                .answering(selected(select, state));
        }
        // A HAVING with no GROUP BY and no aggregate in a select with no FROM filters the one row as a WHERE does.
        final boolean rowHaving = fromless && select.havingClause() != null && select.groupByClause() == null
            && !aggregates(select.selectList()) && !aggregates(select.havingClause());
        final List<FrostlakeParser.BooleanExprContext> conditions = new ArrayList<>();
        PlanNode plan;
        final List<PlanColumn> answered;
        final boolean grouped = select.groupByClause() != null || select.DISTINCT() != null;
        boolean none = false;
        if (fromless) {
            plan = rowPlan(select, rowHaving, conditions);
            answered = selected(select, state);
        } else if (constantReads.containsKey(select)) {
            // A select of constants over catalog tables reads a Generator of as many rows as they hold together
            // (live-verified).
            final Long rows = constantReads.get(select);
            none = rows.longValue() == 0;
            plan = new PlanNode("Generator", NONE, null, Arrays.asList(rows.toString())).holding(rows);
            answered = selected(select, state);
        } else {
            awaitItems(select.tableExpression(), state.getScope());
            if (select.whereClause() != null) {
                final List<FrostlakeParser.BooleanExprContext> where = new ArrayList<>();
                conjuncts(select.whereClause().booleanExpr(), where);
                final boolean nothing = keptConditions(where, conditions, select);
                none = nothing && select.havingClause() == null && select.qualifyClause() == null;
                for (final FrostlakeParser.BooleanExprContext condition : where) {
                    // A HAVING or a QUALIFY still reads the relations, filtered by what the statistics prove false.
                    if (nothing && !none && !conditions.contains(condition) && !holdsQuery(condition)
                            && Boolean.FALSE.equals(rowTruth(condition, weighedRelations(select.tableExpression())))
                            && !Boolean.FALSE.equals(rowTruth(condition, null))) {
                        conditions.add(condition);
                    }
                }
            }
            final List<FrostlakeParser.BooleanExprContext> written = new ArrayList<>(conditions);
            final boolean outerStars = starsEveryRelation;
            starsEveryRelation = writesUnqualifiedStar(select);
            try {
                plan = listPlan(null, select.tableExpression(),
                    none ? new ArrayList<FrostlakeParser.BooleanExprContext>() : conditions, named,
                    state.getScope());
            } finally {
                starsEveryRelation = outerStars;
            }
            if (!none && select.whereClause() != null) {
                final List<FrostlakeParser.BooleanExprContext> where = new ArrayList<>();
                conjuncts(select.whereClause().booleanExpr(), where);
                none = placedBelow(plan, where, written, conditions, weighedRelations(select.tableExpression()),
                    select.tableExpression(), state) && select.havingClause() == null && select.qualifyClause() == null;
            }
            if (none) {
                // A condition folded to false or null leaves no row to read: a Generator of none, and a select of one
                // relation that computes no window reads each of its columns as null (live-verified).
                conditions.clear();
                plan = nothingRead();
                if (!namesColumns && state.getScope().getItems().size() == 1
                        && !computesAWindow(select.selectList())) {
                    state.getScope().nullColumns();
                }
            }
            answered = selected(select, state);
        }
        if (!filteredSequences.isEmpty() && !none) {
            plan = nextvals(allSequences, plan);
            if (!conditions.isEmpty()) {
                plan = filtered(plan, texts(conditions, state));
            }
        } else {
            if (!conditions.isEmpty()) {
                plan = filtered(plan, texts(conditions, state));
            }
            plan = nextvals(sequences, plan);
        }
        final List<FrostlakeParser.BooleanExprContext> groupedConditions = new ArrayList<>();
        final List<FrostlakeParser.BooleanExprContext> plain = new ArrayList<>();
        if (select.havingClause() != null && !rowHaving) {
            final List<FrostlakeParser.BooleanExprContext> having = new ArrayList<>();
            conjuncts(select.havingClause().booleanExpr(), having);
            final Set<String> aggregated = aggregatedAliases(select);
            for (final FrostlakeParser.BooleanExprContext condition : having) {
                final Set<String> read = new LinkedHashSet<>();
                columnsOf(condition, read);
                (aggregates(condition) || meets(read, aggregated) ? groupedConditions : plain).add(condition);
            }
        }
        if (!plain.isEmpty()) {
            plan = filtered(plan, texts(plain, state));
        }
        if (!(none && grouped) && (select.groupByClause() != null || select.DISTINCT() != null
                || !groupedConditions.isEmpty() || aggregates(select.selectList())
                || aggregates(select.qualifyClause()))) {
            plan = operator(groupsBySets(select.groupByClause()) ? "GroupingSets" : "Aggregate").over(plan);
            state.aggregatedBy(plan);
            groupKeys(select, state, answered);
        }
        if (!groupedConditions.isEmpty()) {
            plan = operator("Filter").filtering(texts(groupedConditions, state)).over(plan);
        }
        PlanNode windowedScan = null;
        if (computesAWindow(select.selectList()) || computesAWindow(select.qualifyClause())) {
            windowedScan = plan.isScan() ? plan : null;
            plan = operator("WindowFunction").over(plan);
            state.windowedBy(plan);
        }
        if (select.qualifyClause() != null) {
            final List<FrostlakeParser.BooleanExprContext> qualifying = new ArrayList<>();
            conjuncts(select.qualifyClause().booleanExpr(), qualifying);
            plan = operator("Filter").filtering(texts(qualifying, state)).over(plan);
        }
        for (final String handler : state.getHandlers()) {
            // A handler function is computed by an operator of its own under what reads it (live-verified).
            plan = new PlanNode("ExtensionFunction", NONE, null, Collections.singletonList(handler)).over(plan)
                .named(plan.getNames());
        }
        state.render();
        // The keys an ORDER BY sorts by read the columns as they stand (live-verified).
        state.getScope().readColumns();
        if (windowedScan != null) {
            readTwiceForWindows(select, windowedScan);
        }
        if (several && select.topClause() != null) {
            final Long count = numberOf(select.topClause().INTEGER_LITERAL());
            plan = new PlanNode("Limit", NONE, null, limitTexts(count, null)).over(plan).holding(keptRows(count, plan));
        }
        // A grouped select that reads no row computes nothing (live-verified).
        return plan.answering(none && grouped && aggregates(select.selectList())
            ? Collections.<PlanColumn>emptyList() : answered);
    }

    /**
     * What a SELECT with no FROM reads, as the account compiles it (live-verified): a WHERE condition computed from
     * constants is folded, a true one dropped and a false or null one leaving a Generator of no rows; a condition
     * that calls a function answering anew or a procedure's token stays, as a Filter over an empty ValuesClause. The
     * select reads that ValuesClause too where its items call such a function, where it aggregates, groups or
     * computes a window, or where a HAVING filters its one row (whose conditions stay, before the WHERE's); else a
     * Generator of one row.
     *
     * @param select     the select
     * @param rowHaving  whether its HAVING filters the one row
     * @param conditions receives the conditions the Filter keeps
     * @return the node the select reads
     */
    private PlanNode rowPlan(final FrostlakeParser.SelectClauseContext select, final boolean rowHaving,
                             final List<FrostlakeParser.BooleanExprContext> conditions) {
        boolean none = false;
        if (rowHaving) {
            final List<FrostlakeParser.BooleanExprContext> having = new ArrayList<>();
            conjuncts(select.havingClause().booleanExpr(), having);
            for (final FrostlakeParser.BooleanExprContext condition : having) {
                none |= Boolean.FALSE.equals(rowTruth(condition, null));
                conditions.add(condition);
            }
        }
        if (select.whereClause() != null) {
            final List<FrostlakeParser.BooleanExprContext> where = new ArrayList<>();
            conjuncts(select.whereClause().booleanExpr(), where);
            for (final FrostlakeParser.BooleanExprContext condition : where) {
                final Object truth = rowTruth(condition, null);
                if (Boolean.FALSE.equals(truth)) {
                    none = true;
                } else if (truth instanceof FrostlakeParser.BooleanExprContext) {
                    conditions.add((FrostlakeParser.BooleanExprContext) truth);
                } else if (truth == null && !none && plannedAsStep(condition)) {
                    conditions.add(condition);
                }
            }
        }
        if (none) {
            conditions.clear();
            return nothingRead();
        }
        if (!conditions.isEmpty() || rowHaving || select.groupByClause() != null || aggregates(select.selectList())
                || computesAWindow(select.selectList()) || answersAnew(select.selectList())) {
            return new PlanNode("ValuesClause", NONE, null, Arrays.asList("()"));
        }
        return new PlanNode("Generator", NONE, null, Arrays.asList("1")).holding(Long.valueOf(1));
    }

    /**
     * The rows a query of one select reads where it selects only constants over catalog tables (live-verified): a
     * FROM list of tables with no join condition, a WHERE whose conditions all fold to true, no grouping, aggregate or
     * window, and items that read no column and call no function answering anew. It reads a Generator of as many rows
     * as the tables hold together, or as its LIMIT keeps where that is fewer, whatever its OFFSET; its ORDER BY and its
     * LIMIT are left out. Null for any other query.
     */
    private Long constantRows(final FrostlakeParser.SelectStatementContext query,
                              final FrostlakeParser.SelectClauseContext select) {
        final boolean distinct = select.DISTINCT() != null;
        final boolean limited = query.limitClause() != null || query.fetchClause() != null
            || select.topClause() != null;
        if (select.groupByClause() != null
                || select.havingClause() != null || select.qualifyClause() != null
                || aggregates(select.selectList()) || computesAWindow(select.selectList())
                || answersAnew(select.selectList()) || select.tableExpression() == null) {
            return null;
        }
        for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
            if (!(item instanceof FrostlakeParser.ExprItemContext)) {
                return null;
            }
            final Expression expression = parsed(SelectItemAccessors.getItemExpression(item));
            if (expression == null) {
                return null;
            }
            final PlanFreshCallWalk walk = new PlanFreshCallWalk(executor);
            expression.accept(walk);
            if (walk.readsColumn() || walk.readsQuery()) {
                return null;
            }
        }
        if (select.whereClause() != null) {
            final List<FrostlakeParser.BooleanExprContext> where = new ArrayList<>();
            conjuncts(select.whereClause().booleanExpr(), where);
            final Map<String, Table> relations = weighedRelations(select.tableExpression());
            for (final FrostlakeParser.BooleanExprContext condition : where) {
                if (!Boolean.TRUE.equals(rowTruth(condition, relations))) {
                    return null;
                }
            }
        }
        long rows = 1;
        for (int i = 0; i < select.tableExpression().getChildCount(); i++) {
            final ParseTree child = select.tableExpression().getChild(i);
            FrostlakeParser.TableReferenceContext reference = null;
            if (child instanceof FrostlakeParser.JoinClauseContext) {
                final FrostlakeParser.JoinClauseContext join = (FrostlakeParser.JoinClauseContext) child;
                if (!plainCross(join)) {
                    return null;
                }
                reference = join.tableReference();
            } else if (child instanceof FrostlakeParser.TableReferenceContext) {
                reference = (FrostlakeParser.TableReferenceContext) child;
            }
            if (reference != null) {
                final Long held = storedRows(reference);
                if (held == null) {
                    return null;
                }
                rows *= held.longValue();
            }
        }
        if (limited) {
            final Long count = limitOf(query, select);
            if (count == null) {
                return null;
            }
            rows = Math.min(rows, count.longValue());
        }
        return Long.valueOf(rows);
    }

    /**
     * The rows a derived table holds that selects columns of one catalog table and does nothing more, as many as the
     * table; null for any other item (live-verified).
     */
    private Long derivedRows(final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.SelectStatementContext query = reference.tableSource() == null ? null
            : reference.tableSource().selectStatement();
        if (query == null || reference.LATERAL() != null || reference.pivotClause() != null
                || reference.unpivotClause() != null || reference.matchRecognizeClause() != null
                || reference.sampleClause() != null) {
            return null;
        }
        return selectedRows(query);
    }

    /** The rows of a query that selects columns of one catalog table and does nothing more; null for any other. */
    private Long selectedRows(final FrostlakeParser.SelectStatementContext query) {
        if (query.getChildCount() != 1 || query.selectOperand(0).selectClause() == null) {
            return null;
        }
        final FrostlakeParser.SelectClauseContext select = query.selectOperand(0).selectClause();
        if (select.DISTINCT() != null || select.topClause() != null || select.whereClause() != null
                || select.connectByClause() != null || select.groupByClause() != null || select.havingClause() != null
                || select.qualifyClause() != null || select.tableExpression() == null
                || select.tableExpression().getChildCount() != 1 || aggregates(select.selectList())
                || computesAWindow(select.selectList()) || answersAnew(select.selectList())
                || !(select.tableExpression().getChild(0) instanceof FrostlakeParser.TableReferenceContext)) {
            return null;
        }
        return storedRows((FrostlakeParser.TableReferenceContext) select.tableExpression().getChild(0));
    }

    /** The rows a FROM item that names a catalog table, and nothing more, holds; null for any other item. */
    private Long storedRows(final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        final Long derived = derivedRows(reference);
        if (derived != null) {
            return derived;
        }
        if (reference.LATERAL() != null || reference.pivotClause() != null || reference.unpivotClause() != null
                || reference.matchRecognizeClause() != null || reference.sampleClause() != null
                || reference.identifierList() != null || source == null || source.tableQualifiedName() == null
                || source.timeTravelClause() != null || source.getChildCount() != 1) {
            return null;
        }
        final String[] parts = ParseTreeText.qualifiedNameParts(source.tableQualifiedName());
        if (parts.length == 1 && DerivedRelationPins.cteNamed(reference, parts[0]) != null) {
            return null;
        }
        final Table table = executor.statisticsTable(source);
        return table == null || !table.isCatalogResident() ? null : executor.baseTableRowCount(table);
    }

    /**
     * What a select with no FROM whose WHERE reads a sequence's next value reads (live-verified): a Filter of the
     * conditions not folded to true over a Getnextval for each read, the select list's first, over an empty
     * ValuesClause; a Generator of no rows where a condition is false.
     */
    private PlanNode sequenceFilterPlan(final FrostlakeParser.SelectClauseContext select, final PlanSelect state,
                                        final List<String> sequences) {
        final List<FrostlakeParser.BooleanExprContext> where = new ArrayList<>();
        conjuncts(select.whereClause().booleanExpr(), where);
        final List<FrostlakeParser.BooleanExprContext> kept = new ArrayList<>();
        final boolean none = keptConditions(where, kept, select);
        final List<PlanColumn> answered = selected(select, state);
        if (none) {
            return nothingRead().answering(answered);
        }
        final PlanNode read = nextvals(sequences, new PlanNode("ValuesClause", NONE, null, Arrays.asList("()")));
        return (kept.isEmpty() ? read : filtered(read, texts(kept, state))).answering(answered);
    }

    /**
     * Gathers the conditions of a WHERE over a FROM list that the plan keeps: one computed from constants is folded,
     * a true one dropped (live-verified); of an OR, the sides left beside false ones. One an uncorrelated EXISTS or IN
     * tests becomes a step of its own, or is counted in place (see {@link #countedBesideAStep}).
     *
     * @param where  the WHERE's conditions
     * @param kept   receives the conditions kept
     * @param select the select
     * @return whether a condition is false or null, so that the select reads no row
     */
    private boolean keptConditions(final List<FrostlakeParser.BooleanExprContext> where,
                                   final List<FrostlakeParser.BooleanExprContext> kept,
                                   final FrostlakeParser.SelectClauseContext select) {
        boolean none = false;
        final Map<String, Table> relations = weighedRelations(select.tableExpression());
        for (final FrostlakeParser.BooleanExprContext condition : where) {
            final Object truth = rowTruth(condition, relations);
            if (Boolean.FALSE.equals(truth)) {
                none = true;
            } else if (truth instanceof FrostlakeParser.BooleanExprContext) {
                kept.add((FrostlakeParser.BooleanExprContext) truth);
            } else if (truth == null) {
                kept.add(condition);
            }
        }
        if (!none) {
            final List<FrostlakeParser.BooleanExprContext> counted = select.tableExpression() == null
                ? Collections.<FrostlakeParser.BooleanExprContext>emptyList() : countedBesideAStep(kept);
            for (final FrostlakeParser.BooleanExprContext condition : kept) {
                if (counted.contains(condition)) {
                    stepTests.put(condition, ROWS_COUNTED);
                } else {
                    plannedAsStep(condition);
                }
            }
        }
        return none;
    }

    /**
     * Of several EXISTS over tables that hold rows, the only subqueries of a WHERE over a FROM list, those the plan
     * counts in the condition itself, each as {@code RowCount(ConstantSubquery0) > 0}: all but one, which is a step of
     * its own. None beside a NOT EXISTS, an EXISTS over no row or any other subquery, each of which is
     * a step then. Which one is the step does not show in the plan.
     */
    private List<FrostlakeParser.BooleanExprContext> countedBesideAStep(
            final List<FrostlakeParser.BooleanExprContext> conditions) {
        final List<FrostlakeParser.BooleanExprContext> querying = new ArrayList<>();
        for (final FrostlakeParser.BooleanExprContext condition : conditions) {
            if (holdsQuery(condition)) {
                querying.add(condition);
            }
        }
        if (querying.size() < 2) {
            return Collections.emptyList();
        }
        for (final FrostlakeParser.BooleanExprContext condition : querying) {
            final FrostlakeParser.BooleanExprContext tested = bracketed(condition);
            final FrostlakeParser.ExpressionContext value = tested instanceof FrostlakeParser.ValueExprContext
                ? ((FrostlakeParser.ValueExprContext) tested).expression() : null;
            if (!(value instanceof FrostlakeParser.ExistsExprContext)) {
                return Collections.emptyList();
            }
            final FrostlakeParser.SelectStatementContext query =
                ((FrostlakeParser.ExistsExprContext) value).selectStatement();
            final Long rows = standsAlone(query) ? countedRows(query) : null;
            if (rows == null || rows.longValue() == 0) {
                return Collections.emptyList();
            }
        }
        return querying.subList(1, querying.size());
    }

    /**
     * What a WHERE condition of a select with no FROM comes to: {@code Boolean.TRUE} or {@code Boolean.FALSE} where
     * it is computed from constants (null counting as false), the condition the Filter keeps where it calls a function
     * answering anew — of an OR, the one such side left beside sides that are false — or null where the plan leaves
     * it out unread (a subquery, a condition it cannot compute). Over the one catalog table of a select, a condition
     * the table's statistics settle — its columns' least and greatest values and whether they hold a NULL — is true or
     * false too: {@code n > 0} over 1 and 2, {@code n = 1} over 2 and NULL, and so is one over one of
     * several relations joined (see {@link #settledByStatistics}).
     *
     * @param condition the condition
     * @param relations the relations whose statistics are weighed (see {@link #weighedRelations}), or null
     */
    private Object rowTruth(final FrostlakeParser.BooleanExprContext condition,
                            final Map<String, Table> relations) {
        final FrostlakeParser.BooleanExprContext inner = bracketed(condition);
        if (inner instanceof FrostlakeParser.OrExprContext) {
            final List<FrostlakeParser.BooleanExprContext> left = new ArrayList<>();
            boolean unread = false;
            for (final FrostlakeParser.BooleanExprContext side : ((FrostlakeParser.OrExprContext) inner).booleanExpr()) {
                final Object truth = rowTruth(side, relations);
                if (Boolean.TRUE.equals(truth)) {
                    return Boolean.TRUE;
                }
                if (truth instanceof FrostlakeParser.BooleanExprContext) {
                    left.add((FrostlakeParser.BooleanExprContext) truth);
                } else if (truth == null) {
                    unread = true;
                }
            }
            if (left.isEmpty()) {
                return unread ? null : Boolean.FALSE;
            }
            return left.size() == 1 && !unread ? left.get(0) : condition;
        }
        if (answersAnew(condition)) {
            return condition;
        }
        final Expression expression = parsed(condition);
        if (expression == null) {
            return null;
        }
        final PlanFreshCallWalk walk = new PlanFreshCallWalk(executor);
        expression.accept(walk);
        if (walk.readsQuery()) {
            return null;
        }
        if (walk.readsColumn()) {
            return settledByStatistics(condition, expression, relations);
        }
        final Object value;
        try {
            value = new ExpressionEvaluator(null, executor.getFunctionRegistry(), executor.getCatalog(), executor)
                .evaluate(expression, new Row(new ArrayList<Object>()));
        } catch (final RuntimeException uncomputed) {
            return null;
        }
        if (value == null || Boolean.FALSE.equals(value)) {
            return Boolean.FALSE;
        }
        return Boolean.TRUE.equals(value) ? Boolean.TRUE : null;
    }

    /**
     * What the statistics of the relations a statement reads settle a condition over one of them to: true of every
     * row, or false where no row satisfies it, be it NULL for some; null where they do neither.
     */
    private Boolean settledByStatistics(final FrostlakeParser.BooleanExprContext condition,
                                        final Expression expression, final Map<String, Table> relations) {
        if (relations == null || relations.isEmpty()) {
            return null;
        }
        try {
            final String owner = relations.size() == 1 ? relations.keySet().iterator().next()
                : soleRelation(condition, relations);
            if (owner == null) {
                return null;
            }
            final Map<String, Table> read = Collections.singletonMap(owner, relations.get(owner));
            final Boolean settled = storedValues().settles(expression, relations.get(owner), read);
            return settled == null && storedValues().excludes(ParseTreeText.getOriginalText(condition), read)
                ? Boolean.FALSE : settled;
        } catch (final RuntimeException unread) {
            return null;
        }
    }

    /** The one relation every column a condition names belongs to, by its name; null where there is none such. */
    private static String soleRelation(final FrostlakeParser.BooleanExprContext condition,
                                       final Map<String, Table> relations) {
        final Set<String> owners = new LinkedHashSet<>();
        namesAColumn(condition, owners);
        final List<FrostlakeParser.QualifiedNameExprContext> columns = new ArrayList<>();
        collectColumns(condition, columns);
        for (final FrostlakeParser.QualifiedNameExprContext column : columns) {
            final String[] parts = ParseTreeText.qualifiedNameParts(column.qualifiedName());
            if (parts.length > 1) {
                continue;
            }
            for (final Map.Entry<String, Table> relation : relations.entrySet()) {
                if (relation.getValue().hasColumn(parts[0])) {
                    owners.add(relation.getKey());
                }
            }
        }
        return owners.size() == 1 && relations.containsKey(owners.iterator().next()) ? owners.iterator().next() : null;
    }

    /**
     * The catalog tables a FROM list, or the references of an UPDATE or a DELETE, reads, by the names they are read
     * under, upper-cased: each a table, or a derived table of columns of one, joined by commas, CROSS JOINs and inner
     * joins ON a condition, which leave no column NULL that its table does not hold NULL. Null where the list reads
     * anything else, a table that holds no row or more than {@link #MOST_WEIGHED_ROWS}, or two under one name.
     */
    private Map<String, Table> weighedRelations(final ParserRuleContext list) {
        final Map<String, Table> relations = new LinkedHashMap<>();
        for (int i = 0; list != null && i < list.getChildCount(); i++) {
            final ParseTree child = list.getChild(i);
            FrostlakeParser.TableReferenceContext reference = null;
            if (child instanceof FrostlakeParser.JoinClauseContext) {
                final FrostlakeParser.JoinClauseContext join = (FrostlakeParser.JoinClauseContext) child;
                if (!innerOn(join) && !plainCross(join)) {
                    return null;
                }
                reference = join.tableReference();
            } else if (child instanceof FrostlakeParser.TableReferenceContext) {
                reference = (FrostlakeParser.TableReferenceContext) child;
            }
            if (reference == null) {
                continue;
            }
            final Table table = weighedTable(reference);
            if (table == null) {
                return null;
            }
            final String alias = aliasOf(reference);
            if (relations.put((alias == null ? table.getName() : alias).toUpperCase(Locale.ROOT), table) != null) {
                return null;
            }
        }
        return relations;
    }

    /** The catalog table whose statistics tell of a FROM item's columns under their own names, or null. */
    private Table weighedTable(final FrostlakeParser.TableReferenceContext reference) {
        try {
            final FrostlakeParser.SelectStatementContext expression = expressionRead(reference);
            final Long held = expression == null ? storedRows(reference) : selectedRows(expression);
            if (held == null || held.longValue() == 0 || held.longValue() > MOST_WEIGHED_ROWS) {
                return null;
            }
            final FrostlakeParser.SelectStatementContext query = expression != null ? expression
                : reference.tableSource().selectStatement();
            final FrostlakeParser.TableReferenceContext read = query == null ? reference
                : reference.identifierList() != null ? null : columnsSource(query);
            return read == null ? null : executor.statisticsTable(read.tableSource());
        } catch (final RuntimeException unread) {
            return null;
        }
    }

    /**
     * The query of the common table expression a FROM item names, and nothing more, read as a derived table is;
     * null for any other item, and for an expression that lists its columns or reads its own name.
     */
    private static FrostlakeParser.SelectStatementContext expressionRead(
            final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        if (source == null || source.tableQualifiedName() == null || source.timeTravelClause() != null
                || !aliasOnly(reference)) {
            return null;
        }
        final String[] parts = ParseTreeText.qualifiedNameParts(source.tableQualifiedName());
        final FrostlakeParser.CteDefinitionContext expression =
            parts.length == 1 ? DerivedRelationPins.cteNamed(reference, parts[0]) : null;
        if (expression == null || expression.columnListOptional() != null
                || RecursiveViewChain.reads(expression.selectStatement(), parts[0].toUpperCase(Locale.ROOT))) {
            return null;
        }
        return expression.selectStatement();
    }

    /**
     * The table a query that does nothing more than select from it reads (see {@link #selectedRows}), where it
     * answers the table's columns under their own names; null where it computes or renames one.
     */
    private static FrostlakeParser.TableReferenceContext columnsSource(
            final FrostlakeParser.SelectStatementContext query) {
        final FrostlakeParser.SelectClauseContext select = query.selectOperand(0).selectClause();
        for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
            if (item instanceof FrostlakeParser.StarItemContext
                    && ((FrostlakeParser.StarItemContext) item).starModifier().isEmpty()) {
                continue;
            }
            final Expression column = item instanceof FrostlakeParser.ExprItemContext
                ? parsed(SelectItemAccessors.getItemExpression(item)) : null;
            final String alias = SelectItemAccessors.getItemAlias(item);
            if (!(column instanceof ColumnReferenceExpression)
                    || alias != null && !alias.equals(((ColumnReferenceExpression) column).getColumnName())) {
                return null;
            }
        }
        return (FrostlakeParser.TableReferenceContext) select.tableExpression().getChild(0);
    }

    private StoredColumnValues storedValues() {
        if (storedValues == null) {
            storedValues = new StoredColumnValues(executor);
        }
        return storedValues;
    }

    /**
     * The step of its own an uncorrelated EXISTS, NOT EXISTS or constant IN of a WHERE is planned as, ahead of the
     * query's (live-verified): a Generator of one row or none where the table's row count answers it, else a Limit of
     * one row over what the subquery reads, an IN's comparison among its conditions. The condition then tests what the
     * step answers: {@code Subquery(Step1) > 0}, and {@code = 0} for a NOT EXISTS.
     *
     * @param condition a condition of the WHERE
     * @return whether it became a step
     */
    private boolean plannedAsStep(final FrostlakeParser.BooleanExprContext condition) {
        FrostlakeParser.BooleanExprContext tested = bracketed(condition);
        boolean negated = false;
        while (tested instanceof FrostlakeParser.NotExprContext) {
            negated = !negated;
            tested = bracketed(((FrostlakeParser.NotExprContext) tested).booleanExpr());
        }
        final FrostlakeParser.ExpressionContext value = tested instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) tested).expression() : null;
        final PlanNode read;
        if (value instanceof FrostlakeParser.ExistsExprContext) {
            read = existsStep(((FrostlakeParser.ExistsExprContext) value).selectStatement());
        } else if (value instanceof FrostlakeParser.InSubqueryExprContext && !negated
                && ((FrostlakeParser.InSubqueryExprContext) value).NOT() == null) {
            read = memberStep((FrostlakeParser.InSubqueryExprContext) value);
        } else {
            read = null;
        }
        if (read == null) {
            return false;
        }
        steps.add(bareResult().over(read));
        stepTests.put(condition, "Subquery(Step" + steps.size() + ") " + (negated ? "= 0" : "> 0"));
        return true;
    }

    private PlanNode existsStep(final FrostlakeParser.SelectStatementContext query) {
        if (!standsAlone(query)) {
            return null;
        }
        final Long rows = countedRows(query);
        if (rows != null) {
            final long held = Math.min(1, rows.longValue());
            return new PlanNode("Generator", NONE, null, Arrays.asList(String.valueOf(held)))
                .holding(Long.valueOf(held));
        }
        final PlanNode read = queryPlan(query, new HashMap<String, FrostlakeParser.SelectStatementContext>());
        final FrostlakeParser.SelectClauseContext only =
            query.selectOperand().size() == 1 ? query.selectOperand(0).selectClause() : null;
        if (only != null && only.groupByClause() != null && only.havingClause() == null
                && only.qualifyClause() == null && query.orderByClause() == null
                && !groupsBySets(only.groupByClause()) && !computesAWindow(only.selectList())) {
            // Nobody reads what the select list aggregates over the groups.
            selects.get(only).leaveAggregatesOut();
        }
        return firstRowOf(read);
    }

    /** The rows an EXISTS counts without reading them (see {@link #constantRows}); null where it reads some. */
    private Long countedRows(final FrostlakeParser.SelectStatementContext query) {
        final FrostlakeParser.SelectClauseContext only =
            query.selectOperand().size() == 1 ? query.selectOperand(0).selectClause() : null;
        return only == null || only.FROM() == null ? null : constantRows(query, only);
    }

    /** The step of {@code 1 IN (SELECT n FROM t)}: a constant sought in the one column a plain select reads. */
    private PlanNode memberStep(final FrostlakeParser.InSubqueryExprContext member) {
        final FrostlakeParser.SelectStatementContext query = member.selectStatement();
        final FrostlakeParser.SelectClauseContext only =
            query.selectOperand().size() == 1 ? query.selectOperand(0).selectClause() : null;
        final Expression sought = parsed(member.expression());
        if (only == null || only.FROM() == null || only.DISTINCT() != null || only.groupByClause() != null
                || only.havingClause() != null || only.qualifyClause() != null || only.topClause() != null
                || query.withClause() != null || query.limitClause() != null || query.fetchClause() != null
                || aggregates(only.selectList()) || computesAWindow(only.selectList()) || sought == null
                || !standsAlone(query)) {
            return null;
        }
        final PlanFreshCallWalk walk = new PlanFreshCallWalk(executor);
        sought.accept(walk);
        if (walk.readsColumn() || walk.readsQuery() || walk.fresh()) {
            return null;
        }
        final PlanNode plan = queryPlan(query, new HashMap<String, FrostlakeParser.SelectStatementContext>());
        final List<PlanColumn> answered = plan.getAnswered();
        if (answered == null || answered.size() != 1) {
            return null;
        }
        answered.get(0).markReads();
        final String text = printer(new PlanScope(null)).spell(sought) + " = " + answered.get(0).getText();
        return firstRowOf(filtered(plan, Collections.singletonList(text)));
    }

    private static PlanNode firstRowOf(final PlanNode plan) {
        return new PlanNode("Limit", NONE, null, Collections.singletonList("rowCount: 1")).over(plan);
    }

    /** Whether a subquery reads nothing of the query it stands in: it compiles on its own. */
    private boolean standsAlone(final FrostlakeParser.SelectStatementContext query) {
        try {
            return executor.resolveRelationShape(ParseTreeText.getOriginalText(query), null) != null;
        } catch (final RuntimeException correlated) {
            return false;
        }
    }

    /**
     * The steps the statement's plan carries out ahead of its own, each a Result over what it reads, in the order they
     * are numbered from one.
     *
     * @return the steps
     */
    List<PlanNode> getSteps() {
        return steps;
    }

    /**
     * Whether a part of a select calls a function answering anew outside its subqueries, or a procedure's token there
     * or in a FROM-less scalar subquery the plan inlines (see
     * {@link PlanConstantFold#answersAnew(QueryExecutor, FunctionCallExpression)}).
     */
    private boolean answersAnew(final ParserRuleContext tree) {
        if (ProcedureTokenCalls.holdsPlannedCall(executor, tree)) {
            return true;
        }
        final List<ParserRuleContext> parts = new ArrayList<>();
        if (tree instanceof FrostlakeParser.SelectListContext) {
            for (final FrostlakeParser.SelectItemContext item : ((FrostlakeParser.SelectListContext) tree).selectItem()) {
                if (item instanceof FrostlakeParser.ExprItemContext) {
                    parts.add(SelectItemAccessors.getItemExpression(item));
                }
            }
        } else {
            parts.add(tree);
        }
        for (final ParserRuleContext part : parts) {
            final Expression expression = part == null ? null : parsed(part);
            if (expression != null) {
                final PlanFreshCallWalk walk = new PlanFreshCallWalk(executor);
                expression.accept(walk);
                if (walk.fresh()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Collects the sequences a select list reads NEXTVAL of, one for each read in the order written. */
    private static void sequenceReads(final ParseTree node, final List<String> found) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            if (parts.length > 1 && "NEXTVAL".equalsIgnoreCase(parts[parts.length - 1])) {
                found.add(parts[parts.length - 2].toUpperCase(Locale.ROOT));
            }
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            sequenceReads(node.getChild(i), found);
        }
    }

    /**
     * The names the GETNEXTVAL items of a FROM list answer by — an alias, or the function's name — whose
     * {@code <name>.NEXTVAL} is the item's column rather than a sequence read.
     */
    private static Set<String> drawnNames(final ParseTree list) {
        final Set<String> names = new HashSet<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            ParseTree child = list.getChild(i);
            if (child instanceof FrostlakeParser.JoinClauseContext) {
                child = ((FrostlakeParser.JoinClauseContext) child).tableReference();
            }
            if (child instanceof FrostlakeParser.TableReferenceContext) {
                final FrostlakeParser.TableReferenceContext reference = (FrostlakeParser.TableReferenceContext) child;
                if (reference.tableSource() != null
                        && Getnextval.NAME.equals(calledName(reference.tableSource()))) {
                    final String alias = aliasOf(reference);
                    names.add(alias == null ? Getnextval.NAME : alias.toUpperCase(Locale.ROOT));
                }
            }
        }
        return names;
    }

    /** A Getnextval for each sequence read over the plan, the first read lowest. */
    private static PlanNode nextvals(final List<String> sequences, final PlanNode under) {
        PlanNode plan = under;
        for (final String sequence : sequences) {
            plan = new PlanNode("Getnextval", NONE, null, Arrays.asList(SqlIdentifiers.spellCanonical(sequence)))
                .over(plan);
        }
        return plan;
    }

    /**
     * Gathers the keys a SELECT's Aggregate groups by: those of its GROUP BY, a position or an alias read as the
     * select item it names, every item that aggregates nothing for GROUP BY ALL, and for a DISTINCT its select items.
     * A ROLLUP, a CUBE and GROUPING SETS list no key; the columns they read are read all the same.
     */
    private void groupKeys(final FrostlakeParser.SelectClauseContext select, final PlanSelect state,
                           final List<PlanColumn> answered) {
        final FrostlakeParser.GroupByClauseContext groupBy = select.groupByClause();
        if (groupBy == null) {
            if (select.DISTINCT() != null) {
                for (final PlanColumn column : answered) {
                    column.markReads();
                    if (!column.isConstant()) {
                        state.groupBy(column.getText());
                    }
                }
            }
            return;
        }
        if (groupBy.ALL() != null) {
            for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
                if (item instanceof FrostlakeParser.ExprItemContext) {
                    if (!aggregates(item)) {
                        state.groupBy(text(((FrostlakeParser.ExprItemContext) item).booleanExpr(), state));
                    }
                    continue;
                }
                final List<PlanColumn> starred = starred(item, state.getScope());
                for (final PlanColumn column : starred == null ? Collections.<PlanColumn>emptyList() : starred) {
                    column.markReads();
                    state.groupBy(column.getText());
                }
            }
            return;
        }
        for (final FrostlakeParser.GroupByElementContext element : groupBy.groupByElement()) {
            if (element.booleanExpr() == null) {
                readKeys(element, state);
                continue;
            }
            final Integer position = positionOf(element.booleanExpr());
            final PlanColumn column = position == null ? null : state.getScope().selectedAt(position.intValue());
            if (column != null) {
                column.markReads();
                if (!column.isConstant()) {
                    state.groupBy(column.getText());
                }
            } else {
                final String key = text(element.booleanExpr(), state);
                if (!constantKey(element.booleanExpr(), state)) {
                    state.groupBy(key);
                }
            }
        }
    }

    /**
     * Whether a GROUP BY key is a constant, which the Aggregate leaves out of its keys (live-verified): a literal, a
     * folded constant, or the alias of a select item that is one.
     */
    private boolean constantKey(final FrostlakeParser.BooleanExprContext key, final PlanSelect state) {
        final Expression expression = parsed(key);
        if (expression == null) {
            return false;
        }
        if (expression instanceof ColumnReferenceExpression) {
            final PlanColumn column = state.getScope().resolve((ColumnReferenceExpression) expression);
            return column != null && column.isConstant();
        }
        return new PlanExpressionText(state.getScope(), executor.getFunctionRegistry(), identifierCalls(),
            constants()).isConstant(expression);
    }

    /** Records the columns the keys of a ROLLUP, a CUBE or GROUPING SETS read. */
    private void readKeys(final ParseTree tree, final PlanSelect state) {
        for (int i = 0; i < tree.getChildCount(); i++) {
            final ParseTree child = tree.getChild(i);
            if (child instanceof FrostlakeParser.BooleanExprContext) {
                text((FrostlakeParser.BooleanExprContext) child, state);
            } else {
                readKeys(child, state);
            }
        }
    }

    /**
     * The plan of a list of table references and joins, read from the left over what stands before it. A reference
     * after a comma joins by the conditions of the WHERE that equate it with what stands before it, which are taken
     * from the conditions then, and is a CartesianJoin without one.
     */
    private PlanNode listPlan(final PlanNode start, final ParserRuleContext list,
                              final List<FrostlakeParser.BooleanExprContext> conditions,
                              final Map<String, FrostlakeParser.SelectStatementContext> named,
                              final PlanScope scope) {
        if (start == null) {
            final List<FrostlakeParser.BooleanExprContext> on = new ArrayList<>();
            final List<PlanNode> reads = plainReads(list, named, scope, on);
            if (reads != null) {
                final List<FrostlakeParser.BooleanExprContext> all = new ArrayList<>(conditions);
                all.addAll(on);
                final PlanNode keyed = reads.size() >= 3 ? keyedTables(reads, all, on, scope) : null;
                if (keyed != null) {
                    conditions.retainAll(all);
                    forgetAhead(reads);
                    return keyed;
                }
                if (on.isEmpty()) {
                    forgetAhead(reads);
                    return fold(reads, conditions, scope);
                }
            }
        }
        PlanNode plan = start;
        for (int i = 0; i < list.getChildCount(); i++) {
            final ParseTree child = list.getChild(i);
            if (child instanceof FrostlakeParser.TableReferenceContext) {
                final FrostlakeParser.TableReferenceContext reference = (FrostlakeParser.TableReferenceContext) child;
                if (flattens(reference.tableSource())) {
                    plan = flattened(plan);
                    continue;
                }
                if (Getnextval.NAME.equals(calledName(reference.tableSource()))) {
                    bindDrawn(reference, plan == null && starsEveryRelation);
                    plan = drawn(plan, reference.tableSource(), starsEveryRelation);
                    continue;
                }
                PlanNode read = referencePlan(reference, named, scope);
                if (plan == null || read == null) {
                    plan = plan == null ? read : plan;
                } else {
                    // An item with an outer join of its own is joined before the comma pairs it; inner joins alone are
                    // ordered by what they key, wherever they are written.
                    if (outerJoined(list, i)) {
                        while (i + 1 < list.getChildCount()
                                && list.getChild(i + 1) instanceof FrostlakeParser.JoinClauseContext) {
                            i++;
                            read = joined(read, (FrostlakeParser.JoinClauseContext) list.getChild(i), conditions,
                                named, scope);
                        }
                    }
                    plan = unconditioned(plan, read, conditions, scope);
                }
            } else if (child instanceof FrostlakeParser.JoinClauseContext) {
                plan = joined(plan, (FrostlakeParser.JoinClauseContext) child, conditions, named, scope);
            }
        }
        return plan;
    }

    /**
     * Whether an outer join stands among the joins written after a list's reference and before its next comma, none of
     * them a lateral or an ASOF one.
     */
    private static boolean outerJoined(final ParserRuleContext list, final int reference) {
        boolean outer = false;
        for (int i = reference + 1; i < list.getChildCount()
                && list.getChild(i) instanceof FrostlakeParser.JoinClauseContext; i++) {
            final FrostlakeParser.JoinClauseContext join = (FrostlakeParser.JoinClauseContext) list.getChild(i);
            if (join.LATERAL() != null || join.ASOF() != null || join.tableReference().LATERAL() != null) {
                return false;
            }
            final FrostlakeParser.JoinTypeContext type = join.joinType();
            outer = outer || type != null && (type.LEFT() != null || type.RIGHT() != null || type.FULL() != null);
        }
        return outer;
    }

    /**
     * What each reference of a list reads, in order, when the list holds nothing but tables named, each with its alias
     * at most — no FLATTEN, no time travel, no other source and no join other than an inner one ON a condition — or
     * null; a read may be null, as in {@link #listPlan}.
     *
     * @param on where the conditions of the inner joins are collected, each conjunct apart; null where a join makes
     *           the list one that is not plain
     */
    private List<PlanNode> plainReads(final ParserRuleContext list,
                                      final Map<String, FrostlakeParser.SelectStatementContext> named,
                                      final PlanScope scope, final List<FrostlakeParser.BooleanExprContext> on) {
        final List<FrostlakeParser.TableReferenceContext> references = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            ParseTree child = list.getChild(i);
            if (child instanceof FrostlakeParser.JoinClauseContext) {
                final FrostlakeParser.JoinClauseContext join = (FrostlakeParser.JoinClauseContext) child;
                if (on == null || !innerOn(join)) {
                    return null;
                }
                conjuncts(join.booleanExpr(), on);
                child = join.tableReference();
            }
            if (child instanceof FrostlakeParser.TableReferenceContext) {
                final FrostlakeParser.TableReferenceContext reference = (FrostlakeParser.TableReferenceContext) child;
                final FrostlakeParser.TableSourceContext source = reference.tableSource();
                if (source == null || flattens(source) || source.tableQualifiedName() == null
                        || source.timeTravelClause() != null || !aliasOnly(reference)) {
                    return null;
                }
                references.add(reference);
            }
        }
        if (references.isEmpty()) {
            return null;
        }
        final List<PlanNode> reads = new ArrayList<>();
        for (final FrostlakeParser.TableReferenceContext reference : references) {
            final PlanNode read = referencePlan(reference, named, scope);
            if (read != null) {
                plannedAhead.put(reference, read);
            }
            reads.add(read);
        }
        return reads;
    }

    /** Drops the plans planned ahead that a list has taken as they are. */
    private void forgetAhead(final List<PlanNode> reads) {
        final Iterator<PlanNode> ahead = plannedAhead.values().iterator();
        while (ahead.hasNext()) {
            final PlanNode read = ahead.next();
            for (final PlanNode taken : reads) {
                if (taken == read) {
                    ahead.remove();
                    break;
                }
            }
        }
    }

    /** Whether a join is a plain inner one, written with JOIN or INNER JOIN and an ON condition. */
    private static boolean innerOn(final FrostlakeParser.JoinClauseContext join) {
        return join.ON() != null && join.NATURAL() == null && join.CROSS() == null && join.ASOF() == null
            && join.LATERAL() == null && join.DIRECTED() == null && join.asofMatchCondition() == null
            && (join.joinType() == null || join.joinType().INNER() != null);
    }

    /** Whether a join is a CROSS JOIN and nothing more. */
    private static boolean plainCross(final FrostlakeParser.JoinClauseContext join) {
        return join.CROSS() != null && join.NATURAL() == null && join.LATERAL() == null && join.DIRECTED() == null
            && join.ASOF() == null && join.booleanExpr() == null && join.usingColumnList() == null;
    }

    /** Whether a table reference is its source and an alias, nothing more. */
    private static boolean aliasOnly(final FrostlakeParser.TableReferenceContext reference) {
        if (reference.getChildCount() == 0 || reference.getChild(0) != reference.tableSource()) {
            return false;
        }
        for (int i = 1; i < reference.getChildCount(); i++) {
            final ParseTree child = reference.getChild(i);
            final boolean alias = child instanceof FrostlakeParser.AliasNameContext
                || child instanceof FrostlakeParser.NonJoinKeywordIdentifierContext
                || child instanceof TerminalNode && ((TerminalNode) child).getSymbol().getType() == FrostlakeParser.AS;
            if (!alias) {
                return false;
            }
        }
        return true;
    }

    /**
     * Three or more tables joined by equalities of their columns, as the account orders them. The columns each
     * equality equates fall into classes of columns all equal to one another, so a key no condition writes is
     * implied by two that do. The table that holds the fewest rows — a tie going to the name that sorts first — stands
     * first; then, one at a time, a table that shares a class with what is joined so far: first one keyed to that first
     * table only through such an implied key, then the others, each time the one that holds the most rows, a tie going
     * to the name that sorts last. Each table joins under a JoinFilter, keyed once for each class it shares, on the
     * column of the table that joined earliest; the second table stands first where it holds as many rows as the first
     * (live-verified). Null, for the written order, where an equality names a column without its table, a condition
     * other than such an equality names two of the tables, the tables are not all keyed together, or — over more than
     * three tables, or over classes more than one — two tables hold the fewest rows.
     *
     * @param reads     what each table of the list reads
     * @param conditions the conditions of the WHERE, from which the equalities used are taken
     * @param required  conditions of ON clauses, each of which must be such an equality
     * @param scope     the names the plan resolves, or null where it spells no expression
     * @return the plan, or null
     */
    private PlanNode keyedTables(final List<PlanNode> reads, final List<FrostlakeParser.BooleanExprContext> conditions,
                                 final List<FrostlakeParser.BooleanExprContext> required, final PlanScope scope) {
        final Map<String, PlanNode> tables = new LinkedHashMap<>();
        for (final PlanNode read : reads) {
            if (read == null || rowsOf(read) == null || !"TableScan".equals(read.getOperation())
                    || read.getNames().size() != 1 || tables.put(nameOf(read), read) != null) {
                return null;
            }
        }
        final List<FrostlakeParser.BooleanExprContext> keyConditions = new ArrayList<>();
        final Map<String, String> classOf = new LinkedHashMap<>();
        final Map<String, FrostlakeParser.ExpressionContext> spelled = new HashMap<>();
        final Set<String> writtenPairs = new HashSet<>();
        for (final FrostlakeParser.BooleanExprContext condition : conditions) {
            final Set<String> unqualified = new LinkedHashSet<>();
            columnsOf(condition, unqualified);
            if (!unqualified.isEmpty()) {
                return null;
            }
            final FrostlakeParser.ComparisonExprContext equality = columnEquality(condition);
            final String one = equality == null ? null : keyColumn(equality.expression(0), tables.keySet());
            final String other = equality == null ? null : keyColumn(equality.expression(1), tables.keySet());
            if (one != null && other != null && !tableOfColumn(one).equals(tableOfColumn(other))) {
                keyConditions.add(condition);
                spelled.putIfAbsent(one, equality.expression(0));
                spelled.putIfAbsent(other, equality.expression(1));
                join(classOf, one, other);
                writtenPairs.add(tableOfColumn(one) + '\u0001' + tableOfColumn(other));
                writtenPairs.add(tableOfColumn(other) + '\u0001' + tableOfColumn(one));
                continue;
            }
            final Set<String> qualifiers = new LinkedHashSet<>();
            namesAColumn(condition, qualifiers);
            qualifiers.retainAll(tables.keySet());
            if (qualifiers.size() > 1) {
                return null;
            }
        }
        for (final FrostlakeParser.BooleanExprContext condition : required) {
            if (!keyConditions.contains(condition)) {
                return null;
            }
        }
        final Map<String, Map<String, String>> columnsByTable = new LinkedHashMap<>();
        final List<String> classes = new ArrayList<>();
        for (final String column : classOf.keySet()) {
            final String root = rootOf(classOf, column);
            if (!classes.contains(root)) {
                classes.add(root);
            }
            Map<String, String> held = columnsByTable.get(tableOfColumn(column));
            if (held == null) {
                held = new HashMap<>();
                columnsByTable.put(tableOfColumn(column), held);
            }
            if (held.put(root, column) != null) {
                return null;
            }
        }
        PlanNode first = null;
        for (final PlanNode read : tables.values()) {
            if (first == null || rowsOf(read).longValue() < rowsOf(first).longValue()
                    || rowsOf(read).equals(rowsOf(first)) && nameOf(read).compareTo(nameOf(first)) < 0) {
                first = read;
            }
        }
        boolean tied = false;
        for (final PlanNode read : tables.values()) {
            tied = tied || read != first && rowsOf(read).equals(rowsOf(first));
        }
        if (classes.size() != 1 && tables.size() != 3) {
            return null;
        }
        if (tied && classes.size() != 1) {
            final PlanNode tiedPlan = tiedKeyedTables(new ArrayList<>(tables.values()), first, columnsByTable,
                spelled, scope);
            if (tiedPlan != null) {
                conditions.removeAll(keyConditions);
            }
            return tiedPlan;
        }
        final List<PlanNode> order = new ArrayList<>();
        order.add(first);
        final List<PlanNode> left = new ArrayList<>(tables.values());
        left.remove(first);
        final Map<String, String> firstHeld = heldBy(columnsByTable, nameOf(first));
        while (!left.isEmpty()) {
            PlanNode next = null;
            boolean nextImplied = false;
            for (final PlanNode candidate : left) {
                final Map<String, String> held = heldBy(columnsByTable, nameOf(candidate));
                if (sharedClasses(order, held, columnsByTable).isEmpty()) {
                    continue;
                }
                final boolean implied = meets(firstHeld.keySet(), held.keySet())
                    && !writtenPairs.contains(nameOf(first) + '\u0001' + nameOf(candidate));
                if (next == null || implied && !nextImplied || implied == nextImplied && holdsMore(candidate, next)) {
                    next = candidate;
                    nextImplied = implied;
                }
            }
            if (next == null) {
                return null;
            }
            order.add(next);
            left.remove(next);
        }
        conditions.removeAll(keyConditions);
        PlanNode plan = first;
        for (int i = 1; i < order.size(); i++) {
            final PlanNode next = order.get(i);
            final PlanJoinKeys keys = new PlanJoinKeys(plan, next);
            final Map<String, String> held = heldBy(columnsByTable, nameOf(next));
            for (final String root : sharedClasses(order.subList(0, i), held, columnsByTable)) {
                String earliest = null;
                for (int j = 0; j < i && earliest == null; j++) {
                    earliest = heldBy(columnsByTable, nameOf(order.get(j))).get(root);
                }
                if (scope != null) {
                    keys.key(spelledColumn(spelled.get(earliest), scope), spelledColumn(spelled.get(held.get(root)),
                        scope));
                }
            }
            final boolean turned = i == 1 && rowsOf(next).equals(rowsOf(first));
            final PlanNode before = turned ? next : plan;
            final List<String> texts = keys.texts(before);
            plan = operator("InnerJoin").expressed(texts).over(before).over(joinFiltered(turned ? plan : next, texts))
                .named(both(plan, next));
        }
        return plan;
    }

    /**
     * Three tables keyed by classes of columns that each hold columns of two of them, where the two that hold the
     * fewest rows hold as many: the one of those two keyed to the third — the name that sorts last where both are —
     * joins with the third first, standing first, and the other joins that pair, standing first, its JoinFilter
     * standing over each table of the pair that holds a column of the classes it is keyed by, in place of the pair's
     * own (live-verified). Null where all three hold as many rows or a class holds columns of all three.
     */
    private PlanNode tiedKeyedTables(final List<PlanNode> reads, final PlanNode first,
                                     final Map<String, Map<String, String>> columnsByTable,
                                     final Map<String, FrostlakeParser.ExpressionContext> spelled,
                                     final PlanScope scope) {
        PlanNode largest = null;
        PlanNode other = null;
        for (final PlanNode read : reads) {
            if (read == first) {
                continue;
            }
            if (rowsOf(read).equals(rowsOf(first))) {
                other = read;
            } else {
                largest = read;
            }
        }
        if (largest == null || other == null) {
            return null;
        }
        for (final PlanNode read : reads) {
            for (final String root : heldBy(columnsByTable, nameOf(read)).keySet()) {
                int holders = 0;
                for (final PlanNode holder : reads) {
                    holders += heldBy(columnsByTable, nameOf(holder)).containsKey(root) ? 1 : 0;
                }
                if (holders != 2) {
                    return null;
                }
            }
        }
        final Map<String, String> largestHeld = heldBy(columnsByTable, nameOf(largest));
        final boolean otherKeyed = meets(heldBy(columnsByTable, nameOf(other)).keySet(), largestHeld.keySet());
        final PlanNode paired = otherKeyed ? other : first;
        final PlanNode top = otherKeyed ? first : other;
        final PlanJoinKeys pairKeys = new PlanJoinKeys(paired, largest);
        final PlanJoinKeys topKeys = new PlanJoinKeys(top, paired);
        final Map<String, String> topHeld = heldBy(columnsByTable, nameOf(top));
        final Set<String> topClasses = new HashSet<>();
        for (final PlanNode member : Arrays.asList(paired, largest)) {
            final Map<String, String> held = heldBy(columnsByTable, nameOf(member));
            for (final Map.Entry<String, String> entry : held.entrySet()) {
                final PlanJoinKeys keys = member == paired ? pairKeys : null;
                if (member == paired && largestHeld.containsKey(entry.getKey()) && scope != null) {
                    keys.key(spelledColumn(spelled.get(entry.getValue()), scope),
                        spelledColumn(spelled.get(largestHeld.get(entry.getKey())), scope));
                }
                if (topHeld.containsKey(entry.getKey()) && topClasses.add(entry.getKey()) && scope != null) {
                    topKeys.key(spelledColumn(spelled.get(topHeld.get(entry.getKey())), scope),
                        spelledColumn(spelled.get(entry.getValue()), scope));
                }
            }
        }
        final List<String> pairTexts = pairKeys.texts(paired);
        final List<String> topTexts = topKeys.texts(top);
        final PlanNode pairedLeaf = meets(heldBy(columnsByTable, nameOf(paired)).keySet(), topClasses)
            ? joinFiltered(paired, topTexts) : paired;
        final PlanNode largestLeaf = joinFiltered(largest, meets(largestHeld.keySet(), topClasses) ? topTexts
            : pairTexts);
        final PlanNode pair = operator("InnerJoin").expressed(pairTexts).over(pairedLeaf).over(largestLeaf)
            .named(both(paired, largest));
        return operator("InnerJoin").expressed(topTexts).over(top).over(pair).named(both(top, pair));
    }

    /** The classes, in the order first keyed, that a table's columns share with those of the tables joined. */
    private static List<String> sharedClasses(final List<PlanNode> joined, final Map<String, String> held,
                                              final Map<String, Map<String, String>> columnsByTable) {
        final Set<String> reached = new HashSet<>();
        for (final PlanNode read : joined) {
            reached.addAll(heldBy(columnsByTable, nameOf(read)).keySet());
        }
        final List<String> shared = new ArrayList<>();
        for (final String root : held.keySet()) {
            if (reached.contains(root)) {
                shared.add(root);
            }
        }
        return shared;
    }

    /** Whether a table holds more rows than another, or as many under a name that sorts later. */
    private static boolean holdsMore(final PlanNode one, final PlanNode other) {
        return rowsOf(one).longValue() > rowsOf(other).longValue()
            || rowsOf(one).equals(rowsOf(other)) && nameOf(one).compareTo(nameOf(other)) > 0;
    }

    /** The key columns of a table by their class, in the order first keyed. */
    private static Map<String, String> heldBy(final Map<String, Map<String, String>> columnsByTable,
                                              final String table) {
        final Map<String, String> held = columnsByTable.get(table);
        return held == null ? Collections.<String, String>emptyMap() : held;
    }

    /** A key column as the plan spells it, the column it reads marked. */
    private String spelledColumn(final FrostlakeParser.ExpressionContext column, final PlanScope scope) {
        final PlanExpressionText printer = printer(scope);
        final String text = printer.spell(parsed(column));
        markReads(printer.getReads());
        return text;
    }

    /** The comparison a condition is when it is an equality, or null. */
    private static FrostlakeParser.ComparisonExprContext columnEquality(
            final FrostlakeParser.BooleanExprContext condition) {
        final FrostlakeParser.BooleanExprContext inner = bracketed(condition);
        if (!(inner instanceof FrostlakeParser.ValueExprContext)) {
            return null;
        }
        final FrostlakeParser.ExpressionContext value = ((FrostlakeParser.ValueExprContext) inner).expression();
        return value instanceof FrostlakeParser.ComparisonExprContext
            && ((FrostlakeParser.ComparisonExprContext) value).op.getType() == FrostlakeParser.EQ
            ? (FrostlakeParser.ComparisonExprContext) value : null;
    }

    /**
     * The column an operand names under one of the tables, as its table and its name joined by a separator, or null
     * where the operand is not such a column.
     */
    private static String keyColumn(final FrostlakeParser.ExpressionContext operand, final Set<String> tables) {
        if (!(operand instanceof FrostlakeParser.QualifiedNameExprContext)) {
            return null;
        }
        final String[] parts = ParseTreeText.qualifiedNameParts(
            ((FrostlakeParser.QualifiedNameExprContext) operand).qualifiedName());
        if (parts.length < 2) {
            return null;
        }
        final String table = parts[parts.length - 2].toUpperCase(Locale.ROOT);
        return tables.contains(table) ? table + '\u0001' + parts[parts.length - 1].toUpperCase(Locale.ROOT) : null;
    }

    private static String tableOfColumn(final String column) {
        return column.substring(0, column.indexOf('\u0001'));
    }

    /** Puts two columns in one class. */
    private static void join(final Map<String, String> classOf, final String one, final String other) {
        classOf.putIfAbsent(one, one);
        classOf.putIfAbsent(other, other);
        final String oneRoot = rootOf(classOf, one);
        final String otherRoot = rootOf(classOf, other);
        if (!oneRoot.equals(otherRoot)) {
            classOf.put(otherRoot, oneRoot);
        }
    }

    /** The column that names a column's class. */
    private static String rootOf(final Map<String, String> classOf, final String column) {
        String root = column;
        while (!classOf.get(root).equals(root)) {
            root = classOf.get(root);
        }
        return root;
    }

    /** Reads joined from the left, as written, a null read passed over. */
    private PlanNode fold(final List<PlanNode> reads, final List<FrostlakeParser.BooleanExprContext> conditions,
                          final PlanScope scope) {
        PlanNode folded = null;
        for (final PlanNode read : reads) {
            if (folded == null || read == null) {
                folded = folded == null ? read : folded;
            } else {
                folded = unconditioned(folded, read, conditions, scope);
            }
        }
        return folded;
    }

    /** The one name a table's read answers to. */
    private static String nameOf(final PlanNode read) {
        return read.getNames().iterator().next();
    }

    /**
     * Places the conditions of a WHERE over one relation below the inner joins the relation stands under, each as a
     * Filter over what the relation reads, and over its JoinFilter where it has one; a comparison of a join key with a
     * constant is one over each column the key equates as well, {@code b.n > 1} being {@code A.N > 1} too, and is left
     * out wherever the statistics prove it.
     *
     * @param plan       the joined relations
     * @param where      the conditions as written
     * @param kept       those the statistics leave
     * @param conditions those the joins leave, from which the ones placed are taken
     * @param relations  the relations joined (see {@link #weighedRelations}), or null where they are not known to be
     *                   joined by inner joins alone
     * @param list       the parse tree that lists the relations and their joins
     * @param state      the names the statement reads
     * @return whether a condition a key implies keeps no row, so that the statement reads none
     */
    private boolean placedBelow(final PlanNode plan, final List<FrostlakeParser.BooleanExprContext> where,
                                final List<FrostlakeParser.BooleanExprContext> kept,
                                final List<FrostlakeParser.BooleanExprContext> conditions,
                                final Map<String, Table> relations, final ParserRuleContext list,
                                final PlanSelect state) {
        if (plan == null || !joinsInner(plan)) {
            return false;
        }
        final PlanScope scope = state.getScope();
        final Map<String, List<String>> implied = new LinkedHashMap<>();
        if (relations != null && relations.size() > 1) {
            final List<FrostlakeParser.BooleanExprContext> equalities = new ArrayList<>(kept);
            for (int i = 0; i < list.getChildCount(); i++) {
                if (list.getChild(i) instanceof FrostlakeParser.JoinClauseContext
                        && ((FrostlakeParser.JoinClauseContext) list.getChild(i)).booleanExpr() != null) {
                    conjuncts(((FrostlakeParser.JoinClauseContext) list.getChild(i)).booleanExpr(), equalities);
                }
            }
            for (final FrostlakeParser.BooleanExprContext condition : where) {
                if (impliesNone(condition, equalities, relations, scope, implied)) {
                    return true;
                }
            }
        }
        final Map<String, List<String>> placed = new LinkedHashMap<>();
        final Iterator<FrostlakeParser.BooleanExprContext> each = conditions.iterator();
        while (each.hasNext()) {
            final FrostlakeParser.BooleanExprContext condition = each.next();
            final String owner = stepTests.containsKey(condition) || holdsQuery(condition) ? null
                : soleOwner(condition, scope);
            if (owner == null || !standsBelow(plan, owner)) {
                continue;
            }
            each.remove();
            placedOn(placed, owner).addAll(texts(Collections.singletonList(condition), state));
        }
        for (final Map.Entry<String, List<String>> entry : implied.entrySet()) {
            for (final String text : entry.getValue()) {
                if (standsBelow(plan, entry.getKey()) && !placedOn(placed, entry.getKey()).contains(text)) {
                    placedOn(placed, entry.getKey()).add(text);
                }
            }
        }
        for (final Map.Entry<String, List<String>> entry : placed.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                filterBelow(plan, entry.getKey(), entry.getValue());
            }
        }
        return false;
    }

    /**
     * Gathers what a comparison of one column with a constant implies for the columns equated with it, by the relation
     * each belongs to, those the statistics prove left out; says whether one of them keeps no row.
     */
    private boolean impliesNone(final FrostlakeParser.BooleanExprContext condition,
                                final List<FrostlakeParser.BooleanExprContext> equalities,
                                final Map<String, Table> relations, final PlanScope scope,
                                final Map<String, List<String>> implied) {
        final FrostlakeParser.BooleanExprContext inner = bracketed(condition);
        final FrostlakeParser.ExpressionContext value = inner instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) inner).expression() : null;
        if (!(value instanceof FrostlakeParser.ComparisonExprContext)) {
            return false;
        }
        final FrostlakeParser.ComparisonExprContext comparison = (FrostlakeParser.ComparisonExprContext) value;
        final PlanColumn left = columnRead(comparison.expression(0), scope);
        final PlanColumn right = columnRead(comparison.expression(1), scope);
        final PlanExpressionText constants = printer(scope);
        final Expression other = parsed(comparison.expression(left == null ? 0 : 1));
        if ((left == null) == (right == null) || other == null || !constants.isConstant(other)) {
            return false;
        }
        final PlanColumn compared = left == null ? right : left;
        for (final PlanColumn column : equatedWith(compared, equalities, scope)) {
            final Table table = relations.get(column.getOwner());
            if (table == null) {
                continue;
            }
            final PlanScope renamed = new PlanScope(null);
            final PlanFromItem item = new PlanFromItem(compared.getOwner());
            item.bind(Collections.singletonList(column.named(compared.getName())));
            renamed.add(item);
            final PlanExpressionText printer = printer(renamed);
            final Map<String, Table> read = Collections.singletonMap(column.getOwner(), table);
            for (final String text : placedConjuncts(printer, parsed(condition), condition)) {
                final Boolean settled = storedValues().settles(text, read);
                if (Boolean.FALSE.equals(settled) || settled == null && storedValues().excludes(text, read)) {
                    return true;
                }
                if (settled == null) {
                    markReads(printer.getReads());
                    placedOn(implied, column.getOwner()).add(text);
                }
            }
        }
        return false;
    }

    /** The columns of other relations equalities of columns make equal to a column, one through another. */
    private static List<PlanColumn> equatedWith(final PlanColumn column,
                                                final List<FrostlakeParser.BooleanExprContext> equalities,
                                                final PlanScope scope) {
        final Map<String, PlanColumn> reached = new LinkedHashMap<>();
        reached.put(columnKey(column), column);
        boolean grows = true;
        while (grows) {
            grows = false;
            for (final FrostlakeParser.BooleanExprContext condition : equalities) {
                final FrostlakeParser.ComparisonExprContext equality = columnEquality(condition);
                final PlanColumn one = equality == null ? null : columnRead(equality.expression(0), scope);
                final PlanColumn other = equality == null ? null : columnRead(equality.expression(1), scope);
                if (one != null && other != null
                        && reached.containsKey(columnKey(one)) != reached.containsKey(columnKey(other))) {
                    reached.putIfAbsent(columnKey(one), one);
                    reached.putIfAbsent(columnKey(other), other);
                    grows = true;
                }
            }
        }
        reached.remove(columnKey(column));
        final List<PlanColumn> others = new ArrayList<>();
        for (final PlanColumn equated : reached.values()) {
            if (!equated.getOwner().equals(column.getOwner())) {
                others.add(equated);
            }
        }
        return others;
    }

    private static String columnKey(final PlanColumn column) {
        return column.getOwner() + '\u0001' + column.getName();
    }

    /** The column of a relation an operand names, or null where it is anything else. */
    private static PlanColumn columnRead(final FrostlakeParser.ExpressionContext operand, final PlanScope scope) {
        final Expression column = operand instanceof FrostlakeParser.QualifiedNameExprContext ? parsed(operand) : null;
        final PlanColumn read = column instanceof ColumnReferenceExpression
            ? scope.resolve((ColumnReferenceExpression) column) : null;
        return read == null || read.getOwner() == null || scope.item(read.getOwner()) == null ? null : read;
    }

    /** The one relation all the columns a condition names belong to; null for several, for none and for one unknown. */
    private static String soleOwner(final FrostlakeParser.BooleanExprContext condition, final PlanScope scope) {
        final List<FrostlakeParser.QualifiedNameExprContext> columns = new ArrayList<>();
        collectColumns(condition, columns);
        String owner = null;
        for (final FrostlakeParser.QualifiedNameExprContext column : columns) {
            final PlanColumn read = columnRead(column, scope);
            if (read == null || owner != null && !owner.equals(read.getOwner())) {
                return null;
            }
            owner = read.getOwner();
        }
        return owner;
    }

    private static List<String> placedOn(final Map<String, List<String>> placed, final String relation) {
        List<String> texts = placed.get(relation);
        if (texts == null) {
            texts = new ArrayList<>();
            placed.put(relation, texts);
        }
        return texts;
    }

    private static boolean joinsInner(final PlanNode plan) {
        return "InnerJoin".equals(plan.getOperation()) || "CartesianJoin".equals(plan.getOperation());
    }

    /** Whether a relation stands below inner joins alone, itself no join. */
    private static boolean standsBelow(final PlanNode plan, final String relation) {
        for (final PlanNode child : plan.getChildren()) {
            final boolean only = child.getNames().size() == 1 && child.getNames().contains(relation);
            if (only || (joinsInner(child) || "JoinFilter".equals(child.getOperation()))
                    && standsBelow(child, relation)) {
                return true;
            }
        }
        return false;
    }

    /** Puts what a relation reads below its inner joins (see {@link #standsBelow}) under a Filter. */
    private static boolean filterBelow(final PlanNode plan, final String relation, final List<String> texts) {
        final List<PlanNode> children = plan.getChildren();
        for (int i = 0; i < children.size(); i++) {
            final PlanNode child = children.get(i);
            if (child.getNames().size() == 1 && child.getNames().contains(relation)) {
                children.set(i, underFilter(child, texts));
                return true;
            }
            if ((joinsInner(child) || "JoinFilter".equals(child.getOperation()))
                    && filterBelow(child, relation, texts)) {
                return true;
            }
        }
        return false;
    }

    /** What a JOIN makes of what stands before it and the reference it reads. */
    private PlanNode joined(final PlanNode plan, final FrostlakeParser.JoinClauseContext join,
                            final List<FrostlakeParser.BooleanExprContext> conditions,
                            final Map<String, FrostlakeParser.SelectStatementContext> named, final PlanScope scope) {
        if (flattens(join.tableReference().tableSource())) {
            return flattened(plan);
        }
        final PlanNode read = referencePlan(join.tableReference(), named, scope);
        if (plan == null || read == null) {
            return plan == null ? read : plan;
        }
        final FrostlakeParser.JoinTypeContext type = join.joinType();
        if (join.ASOF() != null) {
            return asof(plan, read, join, scope);
        }
        if (join.CROSS() != null || join.ON() == null && join.USING() == null && join.NATURAL() == null) {
            return unconditioned(plan, read, conditions, scope);
        }
        final PlanJoinKeys keys = new PlanJoinKeys(plan, read);
        final boolean keyed;
        if (join.ON() != null) {
            final List<FrostlakeParser.BooleanExprContext> on = new ArrayList<>();
            conjuncts(join.booleanExpr(), on);
            keyed = keyedBy(takeKeys(on, plan.getNames(), read.getNames()), on, plan, read, keys, scope);
        } else {
            keyed = true;
            sharedKeys(join, plan, read, keys, scope);
        }
        if (type != null && type.LEFT() != null) {
            return outer(plan, read, keyed, keys);
        }
        if (type != null && type.RIGHT() != null) {
            return outer(read, plan, keyed, keys);
        }
        if (type != null && type.FULL() != null) {
            final boolean leftFirst = !holdsFewer(read, plan);
            return operator("FullOuterJoin").expressed(keys.texts(leftFirst ? plan : read))
                .over(leftFirst ? plan : read).over(leftFirst ? read : plan).named(both(plan, read));
        }
        return keyed ? inner(plan, read, keys) : cartesian(plan, read, keys);
    }

    /**
     * An ASOF JOIN: an operator of its own, which matches each left row to its closest right row by the
     * MATCH_CONDITION under the ON or USING keys and keeps the left side whole, so no JoinFilter prunes it (documented:
     * "->ASOF Join  joinKey: (S.LOCATION = R.LOCATION) AND (S.STATE = R.STATE), matchCondition: (S.OBSERVED &gt;=
     * R.OBSERVED)"), each key ANDed to the last (live-verified).
     */
    private PlanNode asof(final PlanNode left, final PlanNode right, final FrostlakeParser.JoinClauseContext join,
                          final PlanScope scope) {
        final PlanJoinKeys keys = new PlanJoinKeys(left, right);
        if (join.ON() != null) {
            final List<FrostlakeParser.BooleanExprContext> on = new ArrayList<>();
            conjuncts(join.booleanExpr(), on);
            keyedBy(takeKeys(on, left.getNames(), right.getNames()), on, left, right, keys, scope);
        } else if (join.USING() != null) {
            sharedKeys(join, left, right, keys, scope);
        }
        final List<String> texts = new ArrayList<>(keys.texts(left));
        // With no key of its own the join is planned on a constant one, and filtered by a constant condition after the
        // match: joinKey: (1 = EXPR1(1)), matchCondition: (…), joinFilter: 1 = 1 (live-verified).
        final boolean keyless = texts.isEmpty();
        if (keyless) {
            texts.add("joinKey: (1 = EXPR1(1))");
        }
        if (join.asofMatchCondition() != null) {
            texts.add("matchCondition: " + matchConditionText(join.asofMatchCondition().booleanExpr(), scope));
        }
        if (keyless) {
            texts.add("joinFilter: 1 = 1");
        }
        return operator("ASOF Join").expressed(texts).over(left).over(right).named(both(left, right));
    }

    /** An ASOF JOIN's MATCH_CONDITION as the plan spells it, in brackets, the columns it reads recorded. */
    private String matchConditionText(final FrostlakeParser.BooleanExprContext condition, final PlanScope scope) {
        final Expression expression = scope == null ? null : parsed(condition);
        if (expression == null) {
            return "(" + ParseTreeText.getOriginalText(condition) + ")";
        }
        final PlanExpressionText printer = printer(scope);
        final String text = printer.spell(expression);
        markReads(printer.getReads());
        return text.startsWith("(") && text.endsWith(")") ? text : "(" + text + ")";
    }

    /**
     * Two sides joined with no condition of their own: an InnerJoin when a condition of the WHERE equates them, a
     * CartesianJoin otherwise. Either join takes the conditions that name columns of both sides for its own.
     */
    private PlanNode unconditioned(final PlanNode left, final PlanNode right,
                                   final List<FrostlakeParser.BooleanExprContext> conditions, final PlanScope scope) {
        final List<FrostlakeParser.BooleanExprContext> keyConditions =
            takeKeys(conditions, left.getNames(), right.getNames());
        final List<FrostlakeParser.BooleanExprContext> across = new ArrayList<>();
        for (int i = conditions.size() - 1; i >= 0; i--) {
            final Set<String> named = new LinkedHashSet<>();
            namesAColumn(conditions.get(i), named);
            if (meets(named, left.getNames()) && meets(named, right.getNames())) {
                across.add(0, conditions.remove(i));
            }
        }
        final PlanJoinKeys keys = new PlanJoinKeys(left, right);
        return keyedBy(keyConditions, across, left, right, keys, scope) ? inner(left, right, keys)
            : cartesian(left, right, keys);
    }

    /**
     * Records, as the plan spells them, the keys a join's equalities make and its other conditions over both sides —
     * a condition over one side only is not the join's — and the columns all of them read; says whether there was a
     * key.
     */
    private boolean keyedBy(final List<FrostlakeParser.BooleanExprContext> keyConditions,
                            final List<FrostlakeParser.BooleanExprContext> others, final PlanNode left,
                            final PlanNode right, final PlanJoinKeys keys, final PlanScope scope) {
        if (scope == null) {
            return !keyConditions.isEmpty();
        }
        for (final FrostlakeParser.BooleanExprContext condition : keyConditions) {
            final FrostlakeParser.ComparisonExprContext comparison = (FrostlakeParser.ComparisonExprContext)
                ((FrostlakeParser.ValueExprContext) bracketed(condition)).expression();
            final Expression one = parsed(comparison.expression(0));
            final Expression other = parsed(comparison.expression(1));
            if (one == null || other == null) {
                continue;
            }
            final PlanExpressionText onePrinter = printer(scope);
            final PlanExpressionText otherPrinter = printer(scope);
            final String oneText = onePrinter.spell(one);
            final String otherText = otherPrinter.spell(other);
            markReads(onePrinter.getReads());
            markReads(otherPrinter.getReads());
            final boolean turned = !onePrinter.getOwners().isEmpty()
                && right.getNames().containsAll(onePrinter.getOwners())
                || !otherPrinter.getOwners().isEmpty() && left.getNames().containsAll(otherPrinter.getOwners());
            keys.key(turned ? otherText : oneText, turned ? oneText : otherText);
        }
        for (final FrostlakeParser.BooleanExprContext condition : others) {
            final Expression expression = parsed(condition);
            if (expression == null) {
                continue;
            }
            final PlanExpressionText printer = printer(scope);
            final String text = printer.spell(expression);
            markReads(printer.getReads());
            if (meets(printer.getOwners(), left.getNames()) && meets(printer.getOwners(), right.getNames())) {
                keys.filter(text);
            }
        }
        return !keyConditions.isEmpty();
    }

    /** Records the keys of a USING or a NATURAL join: each column the two sides share, read on either side. */
    private static void sharedKeys(final FrostlakeParser.JoinClauseContext join, final PlanNode left,
                                   final PlanNode right, final PlanJoinKeys keys, final PlanScope scope) {
        if (scope == null) {
            return;
        }
        final List<String> shared = new ArrayList<>();
        if (join.usingColumnList() != null) {
            for (final FrostlakeParser.QualifiedNameContext column : join.usingColumnList().qualifiedName()) {
                final String[] parts = ParseTreeText.qualifiedNameParts(column);
                shared.add(parts[parts.length - 1]);
            }
        } else {
            for (final PlanFromItem item : scope.getItems()) {
                if (right.getNames().contains(item.getKey()) && item.getColumns() != null) {
                    for (final PlanColumn column : item.getColumns()) {
                        if (scope.resolveIn(left.getNames(), column.getName()) != null) {
                            shared.add(column.getName());
                        }
                    }
                }
            }
        }
        for (final String name : shared) {
            final PlanColumn one = scope.resolveIn(left.getNames(), name);
            final PlanColumn other = scope.resolveIn(right.getNames(), name);
            if (one != null && other != null) {
                one.markReads();
                other.markReads();
                keys.key(one.getText(), other.getText());
            }
        }
    }

    private static boolean meets(final Set<String> some, final Set<String> others) {
        for (final String one : some) {
            if (others.contains(one)) {
                return true;
            }
        }
        return false;
    }

    /** An InnerJoin: the side that holds fewer rows, then the other under a JoinFilter. */
    private static PlanNode inner(final PlanNode left, final PlanNode right, final PlanJoinKeys keys) {
        final boolean leftFirst = holdsFewer(left, right);
        final List<String> texts = keys.texts(leftFirst ? left : right);
        return operator("InnerJoin").expressed(texts).over(leftFirst ? left : right)
            .over(joinFiltered(leftFirst ? right : left, texts)).named(both(left, right));
    }

    private static PlanNode cartesian(final PlanNode left, final PlanNode right, final PlanJoinKeys keys) {
        final boolean leftFirst = holdsFewer(left, right) || generatorTies(right, left);
        return operator("CartesianJoin").expressed(keys.texts(leftFirst ? left : right))
            .over(leftFirst ? left : right).over(leftFirst ? right : left).named(both(left, right));
    }

    /**
     * A LeftOuterJoin, which a RIGHT JOIN is with its sides turned: the side that holds fewer rows first, and the
     * side whose rows are not all kept when both hold as many. Joined on an equality, that side is filtered when it
     * stands first, and filtered above a JoinFilter when it stands second.
     *
     * @param kept  the side whose rows are all kept
     * @param other the side whose rows are kept where they match
     * @param keyed whether the join's condition equates the two sides
     * @param keys  the join's conditions
     */
    private static PlanNode outer(final PlanNode kept, final PlanNode other, final boolean keyed,
                                  final PlanJoinKeys keys) {
        final boolean otherFirst = !holdsFewer(kept, other);
        final List<String> texts = keys.texts(otherFirst ? other : kept);
        final PlanNode join = operator("LeftOuterJoin").expressed(texts);
        if (!keyed) {
            join.over(otherFirst ? other : kept).over(otherFirst ? kept : other);
        } else if (otherFirst) {
            join.over(underFilter(other, keys.nullChecks(other))).over(kept);
        } else {
            join.over(kept).over(underFilter(joinFiltered(other, texts), keys.nullChecks(other)));
        }
        final Set<String> names = new LinkedHashSet<>(kept.getNames());
        names.addAll(other.getNames());
        return join.named(names);
    }

    /** A plan under a Filter of its own checking the given conditions; a plan that is a Filter already takes them. */
    private static PlanNode underFilter(final PlanNode plan, final List<String> checks) {
        return "Filter".equals(plan.getOperation()) ? plan.filtering(checks)
            : operator("Filter").filtering(checks).over(plan).named(plan.getNames());
    }

    /**
     * A plan under a JoinFilter listing the join's conditions, which stands under the plan's own Filters and
     * Aggregates and over each operand of a UnionAll.
     */
    private static PlanNode joinFiltered(final PlanNode plan, final List<String> keys) {
        final String operation = plan.getOperation();
        if ("UnionAll".equals(operation)
                || ("Filter".equals(operation) || "Aggregate".equals(operation)) && plan.getChildren().size() == 1) {
            final PlanNode above = plan.alike();
            for (final PlanNode child : plan.getChildren()) {
                above.over(joinFiltered(child, keys));
            }
            return above.named(plan.getNames()).answering(plan.getAnswered());
        }
        return operator("JoinFilter").expressed(keys).over(plan).named(plan.getNames());
    }

    /** A Flatten over what stands before it, or over a ValuesClause where nothing does. */
    /**
     * A {@code TABLE(GETNEXTVAL(seq))} item: a Getnextval naming the sequence over the relations before it, or over a
     * ValuesClause of one NULL row where it is written first (live-verified).
     */
    private static PlanNode drawn(final PlanNode plan, final FrostlakeParser.TableSourceContext source,
                                  final boolean headRead) {
        // The row of its own holds one NULL where an unqualified star reads it, and nothing otherwise.
        final PlanNode under = plan != null ? plan
            : new PlanNode("ValuesClause", NONE, null, Arrays.asList(headRead ? "(null)" : "()"));
        return new PlanNode("Getnextval", NONE, null, Arrays.asList(drawnSequence(source))).over(under)
            .named(plan == null ? Collections.<String>emptySet() : plan.getNames());
    }

    /**
     * Binds a GETNEXTVAL item's columns into the SELECT's names: its NEXTVAL, spelled by the item's alias or by
     * {@code GETNEXTVAL} and standing in parentheses as an operand, and, where it is written first, the column of the
     * row of its own, {@code VALUES.COLUMN1}, which an unqualified star reads first and a star naming the item does
     * not (live-verified).
     *
     * @param reference the item
     * @param head      whether it is written first under an unqualified star, which reads its row's column
     */
    private void bindDrawn(final FrostlakeParser.TableReferenceContext reference, final boolean head) {
        final PlanFromItem item = pending.remove(reference);
        if (item == null) {
            return;
        }
        final List<PlanColumn> columns = new ArrayList<>();
        if (head) {
            columns.add(new PlanColumn("COLUMN1", "VALUES.COLUMN1", null, Collections.<PlanRead>emptyList(),
                Collections.<String>emptyList(), false));
        }
        final String relation = item.getKey().isEmpty() ? Getnextval.NAME
            : SqlIdentifiers.spellCanonical(item.getKey());
        columns.add(new PlanColumn(Getnextval.COLUMN, relation + "." + Getnextval.COLUMN, SequenceRead.TYPE,
            Collections.<PlanRead>emptyList(), Collections.<String>emptyList(), false).markCompound());
        item.bind(columns);
    }

    /** Whether a select list holds a star that names no relation. */
    private static boolean writesUnqualifiedStar(final FrostlakeParser.SelectClauseContext select) {
        for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
            if (item instanceof FrostlakeParser.StarItemContext) {
                return true;
            }
        }
        return false;
    }

    /** The sequence a GETNEXTVAL item names, as a plan spells it. */
    private static String drawnSequence(final FrostlakeParser.TableSourceContext source) {
        final ParseTree call = source.expression();
        for (int i = 0; call != null && i < call.getChildCount(); i++) {
            final ParseTree child = call.getChild(i);
            ParseTree argument = null;
            if (child instanceof FrostlakeParser.FunctionArgListContext
                    && ((FrostlakeParser.FunctionArgListContext) child).functionArg().size() == 1) {
                argument = ((FrostlakeParser.FunctionArgListContext) child).functionArg(0).booleanExpr();
                if (argument instanceof FrostlakeParser.ValueExprContext) {
                    argument = ((FrostlakeParser.ValueExprContext) argument).expression();
                }
            } else if (child instanceof FrostlakeParser.NamedArgumentListContext
                    && ((FrostlakeParser.NamedArgumentListContext) child).namedArgument().size() == 1) {
                argument = ((FrostlakeParser.NamedArgumentListContext) child).namedArgument(0).expression();
            }
            if (argument instanceof FrostlakeParser.QualifiedNameExprContext) {
                final String[] parts = ParseTreeText.qualifiedNameParts(
                    ((FrostlakeParser.QualifiedNameExprContext) argument).qualifiedName());
                return SqlIdentifiers.spellCanonical(parts[parts.length - 1]);
            }
            if (argument instanceof ParserRuleContext) {
                return ParseTreeText.getOriginalText((ParserRuleContext) argument);
            }
        }
        return "";
    }

    private static PlanNode flattened(final PlanNode plan) {
        return operator("Flatten").over(plan == null ? operator("ValuesClause") : plan)
            .named(plan == null ? Collections.<String>emptySet() : plan.getNames());
    }

    private static Set<String> both(final PlanNode left, final PlanNode right) {
        final Set<String> names = new LinkedHashSet<>(left.getNames());
        names.addAll(right.getNames());
        return names;
    }

    /** Whether the first plan holds fewer rows than the second, as far as both are known. */
    private static boolean holdsFewer(final PlanNode first, final PlanNode second) {
        final Long firstRows = rowsOf(first);
        final Long secondRows = rowsOf(second);
        return firstRows != null && secondRows != null && firstRows.longValue() < secondRows.longValue();
    }

    /**
     * Whether a Generator holds as many rows as the side beside it, which then stands first: {@code FROM g1,
     * TABLE(GENERATOR(ROWCOUNT => g1.n))} over g1's one row scans g1 before the Generator of 1 (live-verified).
     */
    private static boolean generatorTies(final PlanNode generator, final PlanNode other) {
        final Long rows = rowsOf(generator);
        return "Generator".equals(generator.getOperation()) && rows != null && rows.equals(rowsOf(other));
    }

    /** The rows a plan is taken to answer: those its source holds, all of a union's, the larger side's of a join. */
    private static Long rowsOf(final PlanNode node) {
        if (node.getRows() != null) {
            return node.getRows();
        }
        long total = 0;
        long most = 0;
        for (final PlanNode child : node.getChildren()) {
            final Long rows = rowsOf(child);
            if (rows == null) {
                return null;
            }
            total += rows.longValue();
            most = Math.max(most, rows.longValue());
        }
        if (node.getChildren().isEmpty()) {
            return null;
        }
        return Long.valueOf("UnionAll".equals(node.getOperation()) ? total : most);
    }

    /**
     * What a table reference reads, under the Aggregate of a PIVOT or the Unpivot of an UNPIVOT, and under the
     * operators a SAMPLE adds, which a plan numbers and does not list: one, and two for a fixed number of rows.
     */
    private PlanNode referencePlan(final FrostlakeParser.TableReferenceContext reference,
                                   final Map<String, FrostlakeParser.SelectStatementContext> named,
                                   final PlanScope scope) {
        final PlanNode ahead = plannedAhead.remove(reference);
        if (ahead != null) {
            return ahead;
        }
        PlanNode plan = sourcePlan(reference, named, scope);
        if (plan == null) {
            return null;
        }
        final PlanFromItem item = pending.remove(reference);
        if (item != null && reference.pivotClause() == null && reference.unpivotClause() == null) {
            final List<PlanColumn> columns = columnsOf(plan, reference);
            if (columns != null) {
                item.bind(columns);
            }
        }
        final Set<String> names = plan.getNames();
        final PlanNode source = plan;
        for (final ParserRuleContext clause : PivotChain.clauses(reference)) {
            plan = clause instanceof FrostlakeParser.PivotClauseContext
                ? pivotPlan((FrostlakeParser.PivotClauseContext) clause, plan, plan == source ? reference : null)
                : operator("Unpivot").over(plan);
        }
        if (reference.sampleClause() != null) {
            plan = operator("Sample").hidden().over(plan);
            if (reference.sampleClause().ROWS() != null) {
                plan = operator("Sample").hidden().over(plan);
            }
        }
        final String alias = aliasOf(reference);
        return plan.named(alias == null ? names : Collections.singleton(alias.toUpperCase(Locale.ROOT)));
    }

    /**
     * The operators a PIVOT adds over its source, as the account plans it: a Pivot alone where the source carries a
     * column the pivot keeps beside the aggregated and the FOR column; otherwise an Aggregate, over a Pivot for
     * values read as the query runs — IN (ANY) or a subquery (live-verified).
     */
    private PlanNode pivotPlan(final FrostlakeParser.PivotClauseContext pivot, final PlanNode source,
                               final FrostlakeParser.TableReferenceContext reference) {
        if (keepsColumns(pivot, source, reference)) {
            return operator("Pivot").over(source);
        }
        final boolean listed = pivot.pivotInList().pivotValueList() != null;
        return operator("Aggregate").over(listed ? source : operator("Pivot").over(source));
    }

    /** Whether a pivot's source carries a column beside the aggregated and the FOR column; false when unknown. */
    private boolean keepsColumns(final FrostlakeParser.PivotClauseContext pivot, final PlanNode source,
                                 final FrostlakeParser.TableReferenceContext reference) {
        final List<String> columns = sourceColumns(source, reference);
        final Expression argument;
        try {
            argument = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(pivot.aggregateFunction().expression()));
        } catch (final RuntimeException unreadable) {
            return false;
        }
        if (columns == null || !(argument instanceof ColumnReferenceExpression)) {
            return false;
        }
        final String aggregated = ((ColumnReferenceExpression) argument).getColumnName();
        final String forColumn = ParseTreeText.getIdentifier(pivot.pivotColumn);
        for (final String column : columns) {
            if (!column.equalsIgnoreCase(aggregated) && !column.equalsIgnoreCase(forColumn)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The columns a pivot's source answers: a table's, or a derived table's; null for any other source, and where the
     * pivot reads what a step before it made, for which no FROM item is given.
     */
    private List<String> sourceColumns(final PlanNode source, final FrostlakeParser.TableReferenceContext reference) {
        if (reference == null) {
            return null;
        }
        final List<String> names = new ArrayList<>();
        if (reference.tableSource().selectStatement() != null) {
            final List<TableColumn> shape;
            try {
                shape = executor.resolveRelationShape(
                    ParseTreeText.getOriginalText(reference.tableSource().selectStatement()), null);
            } catch (final RuntimeException unresolved) {
                return null;
            }
            if (shape == null) {
                return null;
            }
            for (final TableColumn column : shape) {
                names.add(column.getName());
            }
            return names;
        }
        final Table table = "TableScan".equals(source.getOperation()) ? scannedTable(source) : null;
        if (table == null) {
            return null;
        }
        for (final TableColumn column : table.getColumns()) {
            names.add(column.getName());
        }
        return names;
    }

    private static String aliasOf(final FrostlakeParser.TableReferenceContext reference) {
        if (reference.aliasName() != null) {
            return ParseTreeText.getIdentifier(reference.aliasName());
        }
        return reference.nonJoinKeywordIdentifier() == null ? null
            : reference.nonJoinKeywordIdentifier().getText().toUpperCase(Locale.ROOT);
    }

    /**
     * What a table source reads: a TableScan of a table, the plan of a derived table, of a view or of the common
     * table expression a name stands for, a ValuesClause, a Generator, the joins of a parenthesized group — and no
     * operator for any other source.
     */
    private PlanNode sourcePlan(final FrostlakeParser.TableReferenceContext reference,
                                final Map<String, FrostlakeParser.SelectStatementContext> named,
                                final PlanScope scope) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        if (source.tableQualifiedName() != null) {
            final String written = ParseTreeText.getQualifiedName(source.tableQualifiedName());
            final String[] parts = QualifiedName.parse(written).parts();
            final Set<String> name = Collections.singleton(parts[parts.length - 1].toUpperCase(Locale.ROOT));
            final PlanNode recursion = recursions.get(written.toUpperCase(Locale.ROOT));
            if (recursion != null) {
                // The recursive term reads its own CTE: the clause it feeds back, no operator of its own.
                return new PlanNode("WithReference", NONE, null, NONE).answering(recursion.getAnswered())
                    .readingRecursion(recursion).named(name);
            }
            final FrostlakeParser.SelectStatementContext expression = named.get(written.toUpperCase(Locale.ROOT));
            if (expression != null) {
                final Map<String, FrostlakeParser.SelectStatementContext> others = new HashMap<>(named);
                others.remove(written.toUpperCase(Locale.ROOT));
                final PlanNode recursive = recursivePlan(expression, written, others);
                if (recursive != null) {
                    return recursive.named(name);
                }
                return underListedNames(queryPlan(expression, others), expression).named(name);
            }
            final PlanNode viewed = viewPlan(written);
            return viewed != null ? viewed.named(name) : scan(qualified(written), aliasOf(reference)).named(name);
        }
        if (source.selectStatement() != null) {
            return queryPlan(source.selectStatement(), named).named(Collections.<String>emptySet());
        }
        if (source.semanticViewQuery() != null) {
            return queryPlan(executor.parseSelectStatement(executor.semanticViewText(source.semanticViewQuery())),
                new HashMap<String, FrostlakeParser.SelectStatementContext>()).named(Collections.<String>emptySet());
        }
        if (ValueTuples.of(source) != null) {
            return values(ValueTuples.listOf(source));
        }
        if (source.tableReference() != null) {
            return listPlan(null, source, new ArrayList<FrostlakeParser.BooleanExprContext>(), named, scope);
        }
        final String queried = queriedText(source);
        if (queried != null) {
            // A TO_QUERY handed its text as a literal reads as that query, planned where it stands (live-verified).
            final FrostlakeParser.SelectStatementContext inner = executor.subqueryStatement(queried);
            return inner == null ? calledPlan(queried)
                : queryPlan(inner, new HashMap<String, FrostlakeParser.SelectStatementContext>())
                    .named(Collections.<String>emptySet());
        }
        if ("GENERATOR".equals(calledName(source))) {
            final Long rows = rowCountOf(source) != null ? rowCountOf(source) : pinnedRowCount(source);
            return new PlanNode("Generator", NONE, null,
                rows == null ? NONE : Arrays.asList(rows.toString())).holding(rows);
        }
        return null;
    }

    /**
     * A recursive common table expression as the account plans it (live-verified): a RecursiveWithClause named by the
     * CTE over its anchor and its recursive term, the term reading the clause back where it reads the CTE, and the
     * CTE's columns answered under its name, {@code R.N}; an anchor with no FROM is a ValuesClause, {@code ()}. Null
     * for a CTE that does not read itself, or whose body is other than one anchor and one term after it.
     */
    private PlanNode recursivePlan(final FrostlakeParser.SelectStatementContext body, final String written,
                                   final Map<String, FrostlakeParser.SelectStatementContext> others) {
        final String key = written.toUpperCase(Locale.ROOT);
        final List<FrostlakeParser.SelectOperandContext> operands = body.selectOperand();
        if (operands.size() != 2 || RecursiveViewChain.reads(operands.get(0), key)
                || !RecursiveViewChain.reads(operands.get(1), key)) {
            return null;
        }
        final PlanNode anchor = underListedNames(operandPlan(operands.get(0), others, false), body);
        if (anchor.getAnswered() == null) {
            return null;
        }
        final String[] parts = QualifiedName.parse(written).parts();
        final String spelled = SqlIdentifiers.spellCanonical(parts[parts.length - 1]);
        final List<PlanColumn> columns = new ArrayList<>();
        for (final PlanColumn column : anchor.getAnswered()) {
            columns.add(new PlanColumn(column.getName(), column.getName() == null ? column.getText()
                : spelled + "." + SqlIdentifiers.spellCanonical(column.getName()), column.getType(),
                Collections.<PlanRead>emptyList(), Collections.<String>emptyList(), false));
        }
        final PlanNode recursion = operator("RecursiveWithClause").with(spelled).answering(columns);
        final FrostlakeParser.SelectClauseContext first = operands.get(0).selectClause();
        recursion.over(first != null && first.FROM() == null
            ? new PlanNode("ValuesClause", NONE, null, Arrays.asList("()")) : anchor);
        recursions.put(key, recursion);
        try {
            recursion.over(operandPlan(operands.get(1), others, false));
        } finally {
            recursions.remove(key);
        }
        return recursion;
    }

    /** A common table expression's plan, answering its columns under the names its column list gives them. */
    private static PlanNode underListedNames(final PlanNode plan, final FrostlakeParser.SelectStatementContext body) {
        if (!(body.getParent() instanceof FrostlakeParser.CteDefinitionContext) || plan.getAnswered() == null) {
            return plan;
        }
        final FrostlakeParser.ColumnListOptionalContext listed =
            ((FrostlakeParser.CteDefinitionContext) body.getParent()).columnListOptional();
        if (listed == null || listed.namePart().size() != plan.getAnswered().size()) {
            return plan;
        }
        final List<PlanColumn> renamed = new ArrayList<>();
        for (int i = 0; i < listed.namePart().size(); i++) {
            renamed.add(plan.getAnswered().get(i).named(ParseTreeText.namePartText(listed.namePart(i))));
        }
        return plan.answering(renamed);
    }

    /** The plan of the query a view stands for, its names read in the view's own schema; null for no view. */
    private PlanNode viewPlan(final String written) {
        final View view;
        final String[] home;
        try {
            view = executor.getCatalog().resolveView(scoped(written));
            if (view == null || view.getDefinition() == null || viewDepth >= DEEPEST_VIEW) {
                return null;
            }
            home = QualifiedName.parse(executor.getCatalog().qualifiedObjectName(scoped(written))).parts();
        } catch (final RuntimeException notAView) {
            return null;
        }
        final String[] before = scope;
        scope = home.length == 3 ? new String[] {home[0], home[1]} : before;
        viewDepth++;
        try {
            return queryPlan(executor.subqueryStatement(view.getDefinition()),
                new HashMap<String, FrostlakeParser.SelectStatementContext>());
        } catch (final RuntimeException unread) {
            return null;
        } finally {
            viewDepth--;
            scope = before;
        }
    }

    /** A name as it is read where it stands: a bare name inside a view's body belongs to the view's schema. */
    private String scoped(final String written) {
        if (scope == null) {
            return written;
        }
        final String[] parts = QualifiedName.parse(written).parts();
        if (parts.length == 1) {
            return QualifiedName.join(scope[0], scope[1], parts[0]);
        }
        return parts.length == 2 ? QualifiedName.join(scope[0], parts[0], parts[1]) : written;
    }

    /** A table's name in full, as a plan names the object it reads; the name as written when it cannot be placed. */
    private String qualified(final String written) {
        try {
            return executor.getCatalog().qualifiedObjectName(scoped(written));
        } catch (final RuntimeException unplaced) {
            return written.toUpperCase(Locale.ROOT);
        }
    }

    /** A scan of a table, with the rows the table holds. */
    private PlanNode scan(final String object, final String alias) {
        long rows;
        try {
            rows = executor.getStorageEngine().storedRowCount(object, false);
        } catch (final RuntimeException unread) {
            rows = 0;
        }
        return new PlanNode("TableScan", Arrays.asList(object), alias, NONE).scanning(rows);
    }

    private static PlanNode values(final ParserRuleContext tuples) {
        return new PlanNode("ValuesClause", NONE, null, Arrays.asList(ParseTreeText.getOriginalText(tuples)))
            .holding(Long.valueOf(ValueTuples.of(tuples).size()));
    }

    private static PlanNode operator(final String operation) {
        return new PlanNode(operation, NONE, null, NONE);
    }

    private static PlanNode counted(final List<String> counts) {
        return new PlanNode("Result", NONE, null, counts);
    }

    /** A Filter over a plan; a plan that is a Filter already takes the conditions as more of its own. */
    private static PlanNode filtered(final PlanNode plan, final List<String> conditions) {
        if (plan != null && "Filter".equals(plan.getOperation())) {
            return plan.filtering(conditions);
        }
        final PlanNode filter = operator("Filter").filtering(conditions).over(plan);
        return plan == null ? filter : filter.named(plan.getNames());
    }

    /** Whether a source is a FLATTEN or a SPLIT_TO_TABLE, which a plan lists as a Flatten. */
    private static boolean flattens(final FrostlakeParser.TableSourceContext source) {
        if (source.FLATTEN() != null) {
            return true;
        }
        final String called = calledName(source);
        return "FLATTEN".equals(called) || "SPLIT_TO_TABLE".equals(called);
    }

    /** The name of the table function a source calls, upper-cased; null for a source that calls none. */
    static String calledName(final FrostlakeParser.TableSourceContext source) {
        final ParseTree call = source.tableFunctionExpr() != null ? source.tableFunctionExpr()
            : source.TABLE() != null ? source.expression() : null;
        if (call == null) {
            return null;
        }
        for (int i = 0; i < call.getChildCount(); i++) {
            if (call.getChild(i) instanceof FrostlakeParser.FunctionNameContext) {
                return call.getChild(i).getText().toUpperCase(Locale.ROOT);
            }
        }
        return null;
    }

    /**
     * The source a TO_QUERY handed a CALL reads: an empty ValuesClause answering the call as its one column, the
     * procedure spelled with its parameters' names, {@code P_W2(X)} (live-verified); null for any other text.
     */
    private PlanNode calledPlan(final String text) {
        final FrostlakeParser.SqlScriptContext script;
        try {
            script = QueryExecutor.parsedScriptQuietly(text);
        } catch (final RuntimeException unreadable) {
            return null;
        }
        if (script.flowChain().size() != 1 || script.flowChain(0).statement().size() != 1) {
            return null;
        }
        final FrostlakeParser.StatementContext statement = script.flowChain(0).statement(0);
        if (statement.proceduralStatement() == null || statement.proceduralStatement().callStatement() == null
                || statement.proceduralStatement().callStatement().qualifiedName() == null) {
            return null;
        }
        final FrostlakeParser.CallStatementContext call = statement.proceduralStatement().callStatement();
        final String[] parts = ParseTreeText.qualifiedNameParts(call.qualifiedName());
        final Procedure procedure = calledProcedure(parts,
            call.callArguments() == null ? 0 : call.callArguments().callArgument().size());
        final String name = SqlIdentifiers.spellCanonical(procedure != null ? procedure.getName()
            : parts[parts.length - 1].toUpperCase(Locale.ROOT));
        final StringBuilder spelled = new StringBuilder(name).append('(');
        if (procedure != null) {
            for (int i = 0; i < procedure.getParameters().size(); i++) {
                final Parameter parameter = procedure.getParameters().get(i);
                spelled.append(i > 0 ? ", " : "").append(SqlIdentifiers.spellCanonical(parameter.getName()));
            }
        }
        spelled.append(')');
        return new PlanNode("ValuesClause", NONE, null, Arrays.asList("()")).answering(Collections.singletonList(
            new PlanColumn(name, spelled.toString(), null, Collections.<PlanRead>emptyList(),
                Collections.<String>emptyList(), false)));
    }

    /** The procedure a CALL's name reaches with as many parameters as it writes arguments; null for none. */
    private Procedure calledProcedure(final String[] parts, final int arguments) {
        final List<Schema> schemas = new ArrayList<>();
        if (parts.length == 1) {
            schemas.addAll(executor.searchPathSchemas());
        } else if (parts.length <= 3) {
            final String databaseName = parts.length == 3 ? parts[0] : executor.getCatalog().getCurrentDatabase();
            final Database database = databaseName == null ? null : executor.getCatalog().getDatabase(databaseName);
            final Schema schema = database == null ? null : database.getSchema(parts[parts.length - 2]);
            if (schema != null) {
                schemas.add(schema);
            }
        }
        for (final Schema schema : schemas) {
            for (final Procedure procedure : schema.getProcedureOverloads(parts[parts.length - 1])) {
                if (procedure.getParameters().size() == arguments) {
                    return procedure;
                }
            }
        }
        return null;
    }

    /** The query a TO_QUERY is handed as a string literal, first or by its SQL name, with no bind; null otherwise. */
    private static String queriedText(final FrostlakeParser.TableSourceContext source) {
        final ParserRuleContext text = QueryTextCalls.handed(source);
        if (text == null) {
            return null;
        }
        final Expression parsed = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(text));
        return parsed instanceof LiteralExpression && ((LiteralExpression) parsed).getValue() instanceof String
            ? (String) ((LiteralExpression) parsed).getValue() : null;
    }

    /** The call a tree is, through the single children around it; null when it is anything else. */
    static FrostlakeParser.FunctionCallExprContext onlyCall(final ParseTree tree) {
        ParseTree at = tree;
        while (at != null && !(at instanceof FrostlakeParser.FunctionCallExprContext)) {
            at = at.getChildCount() == 1 ? at.getChild(0) : null;
        }
        return (FrostlakeParser.FunctionCallExprContext) at;
    }

    /** The rows a GENERATOR is asked for by a ROWCOUNT written as a number; null otherwise. */
    private static Long rowCountOf(final ParseTree node) {
        if (node instanceof FrostlakeParser.NamedArgumentContext) {
            final FrostlakeParser.NamedArgumentContext argument = (FrostlakeParser.NamedArgumentContext) node;
            if (argument.expression() != null && "ROWCOUNT".equalsIgnoreCase(argument.variableName().getText())) {
                return numberOfText(argument.expression().getText());
            }
            return null;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final Long rows = rowCountOf(node.getChild(i));
            if (rows != null) {
                return rows;
            }
        }
        return null;
    }

    /**
     * The rows a GENERATOR's ROWCOUNT stands for where it reads columns of the tables beside it that the statistics pin
     * to one value: {@code FROM g1, TABLE(GENERATOR(ROWCOUNT => g1.n + 1))}, g1 holding the one row 1, is a Generator
     * of 2 (live-verified); null where it reads anything else.
     */
    private Long pinnedRowCount(final FrostlakeParser.TableSourceContext source) {
        final FrostlakeParser.ExpressionContext bound = rowCountArgument(source);
        if (bound == null || bound.getStart() == null || bound.getStop() == null || holdsQuery(bound)
                || !GeneratorBounds.foldsItsCalls(bound)) {
            return null;
        }
        final List<FrostlakeParser.QualifiedNameExprContext> columns = new ArrayList<>();
        collectColumns(bound, columns);
        if (columns.isEmpty()) {
            return null;
        }
        final StoredColumnValues stored = new StoredColumnValues(executor);
        final StringBuilder text = new StringBuilder(ParseTreeText.getOriginalText(bound));
        final int base = bound.getStart().getStartIndex();
        for (int i = columns.size() - 1; i >= 0; i--) {
            final FrostlakeParser.QualifiedNameExprContext column = columns.get(i);
            final Object value = pinnedValue(stored, column);
            if (!(value instanceof Number)) {
                return null;
            }
            text.replace(column.getStart().getStartIndex() - base, column.getStop().getStopIndex() - base + 1,
                value.toString());
        }
        try {
            final Object rows = new ExpressionEvaluator(null, executor.getFunctionRegistry(), executor.getCatalog(),
                executor).evaluate(ExpressionEvaluator.parse(text.toString()), null);
            final BigDecimal count = rows instanceof Number ? new BigDecimal(rows.toString()) : null;
            return count == null || count.signum() < 0 || count.stripTrailingZeros().scale() > 0 ? null
                : Long.valueOf(count.longValueExact());
        } catch (final RuntimeException unfolded) {
            return null;
        }
    }

    /** The one value the statistics pin a catalog table's column to, read as {@code t.c}; null for any other. */
    private Object pinnedValue(final StoredColumnValues stored, final FrostlakeParser.QualifiedNameExprContext column) {
        final String[] parts = ParseTreeText.qualifiedNameParts(column.qualifiedName());
        final FrostlakeParser.TableReferenceContext item = parts.length == 2
            ? DerivedRelationPins.fromItem(column, parts[0].toUpperCase(Locale.ROOT)) : null;
        final FrostlakeParser.TableSourceContext source = item == null ? null : item.tableSource();
        if (source == null || source.tableQualifiedName() == null || source.timeTravelClause() != null
                || ParseTreeText.qualifiedNameParts(source.tableQualifiedName()).length == 1
                && DerivedRelationPins.cteNamed(item, ParseTreeText.qualifiedNameParts(
                    source.tableQualifiedName())[0]) != null) {
            return null;
        }
        try {
            final Table table = executor.statisticsTable(source);
            if (table == null || !table.isCatalogResident() || !table.hasColumn(parts[1])) {
                return null;
            }
            final String declared = table.getColumn(parts[1]).getName();
            return stored.holdsOneValue(table, declared) ? stored.oneValueOf(table, declared) : null;
        } catch (final RuntimeException noTable) {
            return null;
        }
    }

    /** The ROWCOUNT a table function's call names, or null. */
    private static FrostlakeParser.ExpressionContext rowCountArgument(final ParseTree node) {
        if (node instanceof FrostlakeParser.NamedArgumentContext) {
            final FrostlakeParser.NamedArgumentContext argument = (FrostlakeParser.NamedArgumentContext) node;
            return "ROWCOUNT".equalsIgnoreCase(argument.variableName().getText()) ? argument.expression() : null;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final FrostlakeParser.ExpressionContext found = rowCountArgument(node.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean holdsQuery(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsQuery(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    private static void collectColumns(final ParseTree node,
                                       final List<FrostlakeParser.QualifiedNameExprContext> into) {
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            into.add((FrostlakeParser.QualifiedNameExprContext) node);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectColumns(node.getChild(i), into);
        }
    }

    private static Long numberOfText(final String written) {
        try {
            return Long.valueOf(written);
        } catch (final NumberFormatException computed) {
            return null;
        }
    }

    /** The conditions a condition joins with AND, in the order written. */
    private static void conjuncts(final FrostlakeParser.BooleanExprContext condition,
                                  final List<FrostlakeParser.BooleanExprContext> into) {
        if (condition instanceof FrostlakeParser.AndExprContext) {
            for (final FrostlakeParser.BooleanExprContext side
                    : ((FrostlakeParser.AndExprContext) condition).booleanExpr()) {
                conjuncts(side, into);
            }
            return;
        }
        final FrostlakeParser.BooleanExprContext inner = bracketed(condition);
        if (inner instanceof FrostlakeParser.AndExprContext) {
            conjuncts(inner, into);
        } else {
            into.add(condition);
        }
    }

    /** The condition a bracketed condition holds; the condition itself when it is not bracketed. */
    private static FrostlakeParser.BooleanExprContext bracketed(final FrostlakeParser.BooleanExprContext condition) {
        if (condition instanceof FrostlakeParser.ValueExprContext) {
            final FrostlakeParser.ExpressionContext value = ((FrostlakeParser.ValueExprContext) condition).expression();
            if (value instanceof FrostlakeParser.ParenExprContext) {
                return bracketed(((FrostlakeParser.ParenExprContext) value).booleanExpr());
            }
        }
        return condition;
    }

    private static String textOf(final List<FrostlakeParser.BooleanExprContext> conditions) {
        final StringBuilder text = new StringBuilder();
        for (final FrostlakeParser.BooleanExprContext condition : conditions) {
            text.append(text.length() == 0 ? "" : " AND ").append(ParseTreeText.getOriginalText(condition));
        }
        return text.toString();
    }

    /**
     * Takes from the conditions those that equate the two sides, in the order written. A condition equates the sides
     * when it is an equality with a column on each side of it, the columns of one side named by one side's names and
     * the other's by the other's — or not named by any, which is taken to be so.
     */
    private static List<FrostlakeParser.BooleanExprContext> takeKeys(
            final List<FrostlakeParser.BooleanExprContext> conditions, final Set<String> left,
            final Set<String> right) {
        final List<FrostlakeParser.BooleanExprContext> keys = new ArrayList<>();
        for (int i = conditions.size() - 1; i >= 0; i--) {
            if (equates(bracketed(conditions.get(i)), left, right)) {
                keys.add(0, conditions.remove(i));
            }
        }
        return keys;
    }

    private static boolean equates(final FrostlakeParser.BooleanExprContext condition, final Set<String> left,
                                   final Set<String> right) {
        if (!(condition instanceof FrostlakeParser.ValueExprContext)) {
            return false;
        }
        final FrostlakeParser.ExpressionContext value = ((FrostlakeParser.ValueExprContext) condition).expression();
        if (!(value instanceof FrostlakeParser.ComparisonExprContext)) {
            return false;
        }
        final FrostlakeParser.ComparisonExprContext comparison = (FrostlakeParser.ComparisonExprContext) value;
        if (comparison.op.getType() != FrostlakeParser.EQ) {
            return false;
        }
        final Set<String> one = new LinkedHashSet<>();
        final Set<String> other = new LinkedHashSet<>();
        if (!namesAColumn(comparison.expression(0), one) || !namesAColumn(comparison.expression(1), other)) {
            return false;
        }
        if (one.isEmpty() || other.isEmpty()) {
            return true;
        }
        return left.containsAll(one) && right.containsAll(other) || right.containsAll(one) && left.containsAll(other);
    }

    /** Whether an expression names a column outside any nested query, collecting the names its columns are under. */
    private static boolean namesAColumn(final ParseTree node, final Set<String> qualifiers) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            if (parts.length > 1) {
                qualifiers.add(parts[parts.length - 2].toUpperCase(Locale.ROOT));
            }
            return true;
        }
        boolean named = false;
        for (int i = 0; i < node.getChildCount(); i++) {
            named = namesAColumn(node.getChild(i), qualifiers) || named;
        }
        return named;
    }

    /** The aliases of the select items that aggregate, upper-cased. */
    private Set<String> aggregatedAliases(final FrostlakeParser.SelectClauseContext select) {
        final Set<String> aliases = new LinkedHashSet<>();
        for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
            if (!(item instanceof FrostlakeParser.ExprItemContext) || !aggregates(item)) {
                continue;
            }
            final FrostlakeParser.ExprItemContext computed = (FrostlakeParser.ExprItemContext) item;
            if (computed.aliasName() != null) {
                aliases.add(ParseTreeText.getIdentifier(computed.aliasName()).toUpperCase(Locale.ROOT));
            } else if (computed.identifier() != null) {
                aliases.add(ParseTreeText.getIdentifier(computed.identifier()).toUpperCase(Locale.ROOT));
            }
        }
        return aliases;
    }

    /** The columns an expression names with no qualifier, upper-cased, outside any nested query. */
    private static void columnsOf(final ParseTree node, final Set<String> into) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            if (parts.length == 1) {
                into.add(parts[0].toUpperCase(Locale.ROOT));
            }
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            columnsOf(node.getChild(i), into);
        }
    }

    private boolean aggregates(final ParseTree node) {
        return node != null && UnreadColumnPruning.containsAggregate(node, executor.getFunctionRegistry());
    }

    /** Whether a GROUP BY groups by ROLLUP, CUBE or GROUPING SETS. */
    private static boolean groupsBySets(final FrostlakeParser.GroupByClauseContext groupBy) {
        if (groupBy == null) {
            return false;
        }
        for (final FrostlakeParser.GroupByElementContext element : groupBy.groupByElement()) {
            if (element.ROLLUP() != null || element.CUBE() != null || element.GROUPING() != null) {
                return true;
            }
        }
        return false;
    }

    /** Whether an OVER clause stands under a node, outside any nested query. */
    /**
     * A WindowFunction straight over a TableScan reads it twice, as a Sort with no row limit does (see
     * {@link PlanNode#readForSort}), when the first window the query writes is a ROW_NUMBER, a RANK or a DENSE_RANK, or
     * a LAG or a LEAD with no PARTITION BY: the scan lists its table twice, the columns that window partitions and
     * orders by first, and GlobalStats counts it twice. A first window of any other function reads the scan once, the
     * windows after it whatever they are, and so does a window over a Filter (all live-verified).
     */
    private static void readTwiceForWindows(final FrostlakeParser.SelectClauseContext select, final PlanNode scan) {
        FrostlakeParser.OverClauseContext first = firstWindow(select.selectList());
        if (first == null) {
            first = firstWindow(select.qualifyClause());
        }
        if (first == null || !readsItsScanTwice(first)) {
            return;
        }
        final Set<String> named = new LinkedHashSet<>();
        if (first.partitionByClause() != null) {
            collectColumns(first.partitionByClause(), named);
        }
        if (first.orderByClause() != null) {
            collectColumns(first.orderByClause(), named);
        }
        scan.readForSort(new ArrayList<>(named));
    }

    /** The first window written under the node, outside nested queries, or null. */
    private static FrostlakeParser.OverClauseContext firstWindow(final ParseTree node) {
        if (node == null || node instanceof FrostlakeParser.SelectStatementContext) {
            return null;
        }
        if (node instanceof FrostlakeParser.OverClauseContext) {
            return (FrostlakeParser.OverClauseContext) node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final FrostlakeParser.OverClauseContext found = firstWindow(node.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Whether a window's function reads its scan twice (see {@link #readTwiceForWindows}). */
    private static boolean readsItsScanTwice(final FrostlakeParser.OverClauseContext window) {
        if (!(window.getParent() instanceof FrostlakeParser.FunctionCallExprContext)) {
            return false;
        }
        final String name = SqlIdentifiers.canonicalText(
            ((FrostlakeParser.FunctionCallExprContext) window.getParent()).functionName().getText());
        return SCAN_TWICE_RANKINGS.contains(name)
            || SCAN_TWICE_OFFSETS.contains(name) && window.partitionByClause() == null;
    }

    private static boolean computesAWindow(final ParseTree node) {
        if (node == null || node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        if (node instanceof FrostlakeParser.OverClauseContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (computesAWindow(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * What an UPDATE or a DELETE reads: the other tables it names joined with its target, as with a table written
     * after them, by the conditions of its WHERE, and filtered by the rest, less those true of every row, its
     * expressions spelled as a SELECT's; a Generator of no rows where a condition is true of none. The target's rows
     * are read whatever columns are, and a DELETE of every row reads no column of its target and is assigned no
     * partition of it.
     */
    private PlanNode read(final String target, final ParserRuleContext statement,
                          final FrostlakeParser.IdentifierContext alias,
                          final FrostlakeParser.WhereClauseContext where, final boolean deletes,
                          final Map<String, FrostlakeParser.SelectStatementContext> named) {
        final String[] parts = QualifiedName.parse(target).parts();
        final String key = alias != null ? ParseTreeText.getIdentifier(alias).toUpperCase(Locale.ROOT)
            : parts[parts.length - 1].toUpperCase(Locale.ROOT);
        final PlanNode scan = scan(target, alias != null ? ParseTreeText.getIdentifier(alias) : null)
            .named(Collections.singleton(key));
        final PlanSelect state = new PlanSelect(new PlanScope(null));
        final PlanScope scope = state.getScope();
        final PlanFromItem item = new PlanFromItem(key);
        scope.add(item);
        final List<PlanColumn> targetColumns = scannedColumns(scan);
        if (targetColumns != null) {
            item.bind(targetColumns);
        }
        awaitItems(statement, scope);
        final List<FrostlakeParser.BooleanExprContext> conditions = new ArrayList<>();
        final List<FrostlakeParser.BooleanExprContext> asWritten = new ArrayList<>();
        final Map<String, Table> relations = writtenRelations(target, key, statement);
        if (where != null) {
            conjuncts(where.booleanExpr(), asWritten);
            for (final FrostlakeParser.BooleanExprContext condition : asWritten) {
                final Object truth = rowTruth(condition, relations);
                if (Boolean.FALSE.equals(truth)) {
                    // A write no row satisfies the condition of reads none.
                    return nothingRead();
                }
                if (!Boolean.TRUE.equals(truth)) {
                    conditions.add(condition);
                }
            }
        }
        final List<FrostlakeParser.BooleanExprContext> kept = new ArrayList<>(conditions);
        final List<FrostlakeParser.BooleanExprContext> on = new ArrayList<>();
        final List<PlanNode> reads = plainReads(statement, named, scope, on);
        PlanNode plan = null;
        if (reads != null && reads.size() >= 2 - (on.isEmpty() ? 0 : 1)) {
            final List<PlanNode> all = new ArrayList<>(reads);
            all.add(scan);
            final List<FrostlakeParser.BooleanExprContext> taken = new ArrayList<>(conditions);
            taken.addAll(on);
            plan = all.size() >= 3 ? keyedTables(all, taken, on, scope) : null;
            if (plan != null) {
                conditions.retainAll(taken);
            }
        }
        if (reads != null && (plan != null || on.isEmpty())) {
            forgetAhead(reads);
        }
        if (plan == null) {
            final PlanNode others = reads != null && on.isEmpty() ? fold(reads, conditions, scope)
                : listPlan(null, statement, conditions, named, scope);
            if (others == null && conditions.isEmpty() && deletes) {
                return scan.unread();
            }
            plan = others == null ? scan : unconditioned(others, scan, conditions, scope);
        }
        if (placedBelow(plan, asWritten, kept, conditions, relations, statement, state)) {
            return nothingRead();
        }
        if (statement instanceof FrostlakeParser.UpdateStatementContext) {
            for (final FrostlakeParser.AssignmentContext assignment
                    : ((FrostlakeParser.UpdateStatementContext) statement).assignmentList().assignment()) {
                text(assignment.booleanExpr(), state);
            }
        }
        if (!conditions.isEmpty()) {
            plan = filtered(plan, texts(conditions, state));
        }
        scan.readsUnlisted();
        listReads(plan);
        return plan;
    }

    /**
     * The table an UPDATE or a DELETE writes and those it reads beside it, where the statistics of all are weighed
     * (see {@link #weighedRelations}); null otherwise.
     */
    private Map<String, Table> writtenRelations(final String target, final String name,
                                                final ParserRuleContext statement) {
        final Map<String, Table> others = weighedRelations(statement);
        final Table written = weighedTarget(target);
        if (others == null || written == null || others.containsKey(name)) {
            return null;
        }
        final Map<String, Table> relations = new LinkedHashMap<>();
        relations.put(name, written);
        relations.putAll(others);
        return relations;
    }

    /** The table a statement writes, where its statistics are weighed (see {@link #weighedRelations}), or null. */
    private Table weighedTarget(final String target) {
        try {
            final Table table = executor.getCatalog().resolveTable(target);
            if (table == null || !table.isCatalogResident()) {
                return null;
            }
            table.setQualifiedName(executor.getFullyQualifiedTableName(target));
            final Long held = executor.baseTableRowCount(table);
            return held == null || held.longValue() == 0 || held.longValue() > MOST_WEIGHED_ROWS ? null : table;
        } catch (final RuntimeException unread) {
            return null;
        }
    }

    /**
     * A multi-table INSERT: one Insert into its tables, in the order written and each once, over the query it reads;
     * the Result names a count for each table when there are several.
     */
    private PlanNode severalInserts(final FrostlakeParser.MultiTableInsertStatementContext insert,
                                    final Map<String, FrostlakeParser.SelectStatementContext> named) {
        MultiTableInsertShape.require(insert);
        final Set<String> targets = new LinkedHashSet<>();
        targetsOf(insert, targets);
        final List<String> counts = new ArrayList<>();
        for (final String target : targets) {
            final String[] parts = QualifiedName.parse(target).parts();
            counts.add(targets.size() == 1 ? "number of rows inserted"
                : "number of rows inserted into " + parts[parts.length - 1]);
        }
        return counted(counts).over(new PlanNode("Insert", new ArrayList<>(targets), null, NONE)
            .over(queryPlan(insert.selectStatement(), named)));
    }

    private void targetsOf(final ParseTree node, final Set<String> into) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (node instanceof FrostlakeParser.MultiInsertIntoContext) {
            into.add(qualified(executor.resolveObjectName(((FrostlakeParser.MultiInsertIntoContext) node).objectName())));
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            targetsOf(node.getChild(i), into);
        }
    }

    /**
     * The join of a MERGE by the equalities of its ON; null, for the join that spells no condition,
     * where the ON holds anything else or the columns of a side are not known.
     * <ul>
     *   <li>With MATCHED clauses alone an InnerJoin, the side that holds fewer rows first and the target where both
     *       hold as many. A key is checked against NULL where its rows hold one.</li>
     *   <li>With NOT MATCHED clauses alone an AntiJoin, the target under an Aggregate that groups by its keys; it is
     *       not listed, though numbered, where the source stands first.</li>
     *   <li>With both a LeftOuterJoin that keeps the source, the target's keys checked against NULL.</li>
     *   <li>By a value of a VALUES source of one row, no key at all (see {@link #valueMerge}).</li>
     * </ul>
     */
    private PlanNode spelledMerge(final FrostlakeParser.MergeStatementContext merge, final PlanNode target,
                                  final PlanNode source, final boolean inserts, final boolean writes) {
        final String sourceName = mergeSourceName(merge);
        final String targetName = relationKey(target);
        final List<PlanColumn> targetColumns = scannedColumns(target);
        final List<PlanColumn> sourceColumns = mergeSourceColumns(merge, source, sourceName);
        if (sourceName == null || sourceName.equals(targetName) || targetColumns == null || sourceColumns == null) {
            return null;
        }
        final PlanScope names = new PlanScope(null);
        final PlanFromItem targetItem = new PlanFromItem(targetName);
        targetItem.bind(targetColumns);
        names.add(targetItem);
        final PlanFromItem sourceItem = new PlanFromItem(sourceName);
        sourceItem.bind(sourceColumns);
        names.add(sourceItem);
        final PlanNode namedTarget = target.named(Collections.singleton(targetName));
        final PlanNode namedSource = source.named(Collections.singleton(sourceName));
        if (!inserts && merge.mergeSource() instanceof FrostlakeParser.MergeSourceValuesContext) {
            final PlanNode valued = valueMerge(merge, namedTarget, targetItem, sourceItem, names);
            if (valued != null) {
                return valued;
            }
        }
        final List<FrostlakeParser.BooleanExprContext> on = new ArrayList<>();
        conjuncts(merge.booleanExpr(), on);
        final PlanJoinKeys keys = new PlanJoinKeys(namedTarget, namedSource);
        final List<FrostlakeParser.BooleanExprContext> equalities =
            takeKeys(on, namedTarget.getNames(), namedSource.getNames());
        if (!on.isEmpty() || !keyedBy(equalities, on, namedTarget, namedSource, keys, names)) {
            return null;
        }
        for (final FrostlakeParser.MergeClauseContext clause : merge.mergeClause()) {
            readByClause(clause, sourceColumns, names);
        }
        listReads(namedTarget);
        listReads(namedSource);
        if (inserts && writes) {
            return outer(namedSource, namedTarget, true, keys);
        }
        if (inserts) {
            final List<PlanColumn> keyColumns = new ArrayList<>();
            final List<String> checks = keys.nullChecks(namedTarget);
            for (final PlanColumn column : targetColumns) {
                if (checks.contains(column.getText() + NOT_NULL)) {
                    keyColumns.add(column);
                }
            }
            if (!holdsFewer(namedSource, namedTarget)) {
                return operator("AntiJoin").expressed(keys.texts(namedTarget))
                    .over(grouped(keyColumns, namedTarget)).over(namedSource);
            }
            final List<String> texts = keys.texts(namedSource);
            final PlanNode aggregate = grouped(keyColumns, joinFiltered(namedTarget, texts));
            return operator("AntiJoin").expressed(texts).over(namedSource)
                .over(aggregate.hidden());
        }
        final List<String> targetChecks = keys.nullChecks(namedTarget);
        final List<String> sourceChecks = keys.nullChecks(namedSource);
        keepNullable(targetChecks, namedTarget, targetColumns);
        keepNullable(sourceChecks, namedSource, sourceColumns);
        final boolean sourceFirst = holdsFewer(namedSource, namedTarget);
        final PlanNode first = sourceFirst ? namedSource : namedTarget;
        final PlanNode second = joinFiltered(sourceFirst ? namedTarget : namedSource, keys.texts(first));
        final List<String> firstChecks = sourceFirst ? sourceChecks : targetChecks;
        final List<String> secondChecks = sourceFirst ? targetChecks : sourceChecks;
        return operator("InnerJoin").expressed(keys.texts(first))
            .over(firstChecks.isEmpty() ? first : underFilter(first, firstChecks))
            .over(secondChecks.isEmpty() ? second : underFilter(second, secondChecks));
    }

    /** Leaves of a side's NULL checks those over a stored column that holds a NULL. */
    private void keepNullable(final List<String> checks, final PlanNode side, final List<PlanColumn> columns) {
        final List<String> nullable = new ArrayList<>();
        for (final PlanColumn column : columns) {
            if (side.isScan() && checks.contains(column.getText() + NOT_NULL) && column.getStoredTable() != null
                    && mayHoldNull(column, side)) {
                nullable.add(column.getText() + NOT_NULL);
            }
        }
        checks.retainAll(nullable);
    }

    /** Records the columns a clause of a MERGE reads: in its condition, in what it sets and in what it inserts. */
    private void readByClause(final FrostlakeParser.MergeClauseContext clause, final List<PlanColumn> sourceColumns,
                              final PlanScope names) {
        final List<FrostlakeParser.BooleanExprContext> read = new ArrayList<>();
        if (clause.booleanExpr() != null) {
            read.add(clause.booleanExpr());
        }
        if (clause.ALL() != null) {
            for (final PlanColumn column : sourceColumns) {
                column.markReads();
            }
        }
        if (clause.assignmentList() != null) {
            for (final FrostlakeParser.AssignmentContext assignment : clause.assignmentList().assignment()) {
                read.add(assignment.booleanExpr());
            }
        }
        if (clause.valueTuple() != null) {
            read.addAll(clause.valueTuple().valueList().booleanExpr());
        }
        for (final FrostlakeParser.BooleanExprContext part : read) {
            final List<FrostlakeParser.QualifiedNameExprContext> columns = new ArrayList<>();
            collectColumns(part, columns);
            for (final FrostlakeParser.QualifiedNameExprContext column : columns) {
                final PlanColumn named = columnRead(column, names);
                if (named != null) {
                    named.markReads();
                }
            }
        }
    }

    /**
     * A MERGE that writes the rows of a table by comparing a column with a value of a VALUES source of one
     * row: the value stands in a Filter of the target, {@code E.N = 1}, beside a ValuesClause that
     * answers no column, and a target whose values the comparison excludes is assigned no partition. A whole number
     * written as a text is that number, compared with the column in parentheses, {@code (E.N) = 1}, and the
     * ValuesClause stands first then. Null for any other source or ON, for a value
     * that is no literal, and for a text compared
     * with anything but whole numbers or texts.
     */
    private PlanNode valueMerge(final FrostlakeParser.MergeStatementContext merge, final PlanNode target,
                                final PlanFromItem targetItem, final PlanFromItem sourceItem,
                                final PlanScope names) {
        final List<FrostlakeParser.ValueTupleContext> rows =
            ((FrostlakeParser.MergeSourceValuesContext) merge.mergeSource()).valueTupleList().valueTuple();
        final FrostlakeParser.BooleanExprContext on = bracketed(merge.booleanExpr());
        final FrostlakeParser.ExpressionContext compared = on instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) on).expression() : null;
        if (rows.size() != 1 || !(compared instanceof FrostlakeParser.ComparisonExprContext)) {
            return null;
        }
        final FrostlakeParser.ComparisonExprContext comparison = (FrostlakeParser.ComparisonExprContext) compared;
        final PlanColumn left = columnRead(comparison.expression(0), names);
        final PlanColumn right = columnRead(comparison.expression(1), names);
        if (left == null || right == null || left.getOwner().equals(right.getOwner())) {
            return null;
        }
        final boolean targetLeft = left.getOwner().equals(targetItem.getKey());
        final PlanColumn column = targetLeft ? left : right;
        int place = 0;
        while (!sourceItem.getColumns().get(place).getName().equals((targetLeft ? right : left).getName())) {
            place++;
        }
        final FrostlakeParser.BooleanExprContext written = rows.get(0).valueList().booleanExpr(place);
        final Expression value = parsed(written);
        final boolean negated = value instanceof UnaryOperationExpression
            && ((UnaryOperationExpression) value).getOperator() == UnaryOperator.NEGATE
            && ((UnaryOperationExpression) value).getOperand() instanceof LiteralExpression;
        if (!negated && !(value instanceof LiteralExpression)
                || value instanceof LiteralExpression && ((LiteralExpression) value).getType() == LiteralType.NULL) {
            return null;
        }
        String literal = ParseTreeText.getOriginalText(written);
        String operand = column.getText();
        boolean converted = false;
        if (value instanceof LiteralExpression && ((LiteralExpression) value).getType() == LiteralType.STRING
                && !(column.getType() instanceof StringType)) {
            final Long number = numberOfText(String.valueOf(((LiteralExpression) value).getValue()));
            if (number == null || !(column.getType() instanceof NumericType)
                    || NumericType.isApproximate(column.getType()) || ((NumericType) column.getType()).getScale() != 0) {
                return null;
            }
            literal = number.toString();
            operand = "(" + operand + ")";
            converted = true;
        }
        final String operator = " " + comparison.op.getText() + " ";
        final String condition = targetLeft ? operand + operator + literal : literal + operator + operand;
        final List<String> texts;
        if (converted) {
            texts = Collections.singletonList(condition);
        } else {
            texts = printer(names).conjuncts(ExpressionEvaluator.parse(condition));
        }
        column.markReads();
        for (final FrostlakeParser.MergeClauseContext clause : merge.mergeClause()) {
            readByClause(clause, sourceItem.getColumns(), names);
        }
        listReads(target);
        final Table table = weighedTarget(target.getObjects().get(0));
        if (table != null && storedValues().excludes(condition, Collections.singletonMap(targetItem.getKey(), table))) {
            target.unread();
        }
        final PlanNode filter = filtered(target, texts);
        final PlanNode row = new PlanNode("ValuesClause", NONE, null, Arrays.asList("()"));
        return operator("CartesianJoin").over(converted ? row : filter).over(converted ? filter : row);
    }

    /**
     * Whether a key of a MERGE may be NULL: its rows hold one, or cannot be read. Of a table of more than
     * {@link #MOST_WEIGHED_ROWS} rows none is taken to.
     */
    private boolean mayHoldNull(final PlanColumn column, final PlanNode target) {
        return target.getRows().longValue() <= MOST_WEIGHED_ROWS
            && !Boolean.FALSE.equals(storedValues().holdsNull(column.getStoredTable(), column.getStoredColumn()));
    }

    /** The name a MERGE's source is read under, upper-cased: its alias, else its table's name; null for none. */
    private String mergeSourceName(final FrostlakeParser.MergeStatementContext merge) {
        final FrostlakeParser.IdentifierContext alias = mergeAlias(merge, false);
        if (alias != null) {
            return ParseTreeText.getIdentifier(alias).toUpperCase(Locale.ROOT);
        }
        if (merge.mergeSource() instanceof FrostlakeParser.MergeSourceTableContext) {
            final String[] parts = QualifiedName.parse(executor.resolveObjectName(
                ((FrostlakeParser.MergeSourceTableContext) merge.mergeSource()).objectName())).parts();
            return parts[parts.length - 1].toUpperCase(Locale.ROOT);
        }
        return null;
    }

    /** The alias a MERGE gives its target, or its source; null where it gives none. */
    private static FrostlakeParser.IdentifierContext mergeAlias(final FrostlakeParser.MergeStatementContext merge,
                                                                final boolean ofTarget) {
        for (final FrostlakeParser.IdentifierContext alias : merge.identifier()) {
            if (alias.getStart().getTokenIndex() < merge.USING().getSymbol().getTokenIndex() == ofTarget) {
                return alias;
            }
        }
        return null;
    }

    /** The columns a MERGE's source answers, under the names its column list gives them; null where not known. */
    private List<PlanColumn> mergeSourceColumns(final FrostlakeParser.MergeStatementContext merge,
                                                final PlanNode source, final String sourceName) {
        final List<PlanColumn> columns = new ArrayList<>();
        if (merge.mergeSource() instanceof FrostlakeParser.MergeSourceValuesContext) {
            final int width = ((FrostlakeParser.MergeSourceValuesContext) merge.mergeSource()).valueTupleList()
                .valueTuple(0).valueList().booleanExpr().size();
            for (int i = 0; i < width && sourceName != null; i++) {
                final String name = listedName(merge, i, "COLUMN" + (i + 1));
                columns.add(new PlanColumn(name, SqlIdentifiers.spellCanonical(sourceName) + "."
                    + SqlIdentifiers.spellCanonical(name), null, Collections.<PlanRead>emptyList(),
                    Collections.<String>emptyList(), false));
            }
            return columns;
        }
        final List<PlanColumn> answered = source.getAnswered() != null ? source.getAnswered()
            : source.isScan() ? scannedColumns(source) : null;
        for (int i = 0; answered != null && i < answered.size(); i++) {
            columns.add(answered.get(i).named(listedName(merge, i, answered.get(i).getName())));
        }
        return answered == null ? null : columns;
    }

    /** The name a MERGE's source column list gives the column at an index, or the one it has without. */
    private static String listedName(final FrostlakeParser.MergeStatementContext merge, final int index,
                                     final String unlisted) {
        return merge.identifierList() == null || merge.identifierList().identifier().size() <= index ? unlisted
            : ParseTreeText.getIdentifier(merge.identifierList().identifier(index));
    }

    /** The name a scan's relation is referred to by, upper-cased: its alias, else its table's name. */
    private static String relationKey(final PlanNode scan) {
        final String[] parts = QualifiedName.parse(scan.getObjects().get(0)).parts();
        return (scan.getAlias() != null ? scan.getAlias() : parts[parts.length - 1]).toUpperCase(Locale.ROOT);
    }

    /**
     * A MERGE: the counts its clauses answer, the write, and its source joined with its target as with a table
     * written after it — an InnerJoin when every clause is for a match, an AntiJoin of the source with the aggregated
     * target when none is, and otherwise a LeftOuterJoin that keeps the source.
     */
    private PlanNode merged(final FrostlakeParser.MergeStatementContext merge,
                            final Map<String, FrostlakeParser.SelectStatementContext> named) {
        boolean inserts = false;
        boolean updates = false;
        boolean deletes = false;
        for (final FrostlakeParser.MergeClauseContext clause : merge.mergeClause()) {
            inserts = inserts || clause.INSERT() != null;
            updates = updates || clause.UPDATE() != null;
            deletes = deletes || clause.DELETE() != null;
        }
        final List<String> counts = new ArrayList<>();
        if (inserts) {
            counts.add(MERGE_INSERTS);
        }
        if (updates) {
            counts.add(MERGE_UPDATES);
        }
        if (deletes) {
            counts.add(MERGE_DELETES);
        }
        final String object = qualified(executor.resolveObjectName(merge.objectName()));
        final FrostlakeParser.IdentifierContext targetAlias = mergeAlias(merge, true);
        final FrostlakeParser.IdentifierContext sourceAlias = mergeAlias(merge, false);
        final PlanNode target = scan(object, targetAlias == null ? null : ParseTreeText.getIdentifier(targetAlias));
        final FrostlakeParser.MergeSourceContext written = merge.mergeSource();
        final PlanNode source;
        if (written instanceof FrostlakeParser.MergeSourceTableContext) {
            final String name = executor.resolveObjectName(((FrostlakeParser.MergeSourceTableContext) written).objectName());
            final PlanNode viewed = viewPlan(name);
            source = viewed != null ? viewed
                : scan(qualified(name), sourceAlias == null ? null : ParseTreeText.getIdentifier(sourceAlias));
        } else if (written instanceof FrostlakeParser.MergeSourceSubqueryContext) {
            source = queryPlan(((FrostlakeParser.MergeSourceSubqueryContext) written).selectStatement(), named);
        } else {
            source = values(((FrostlakeParser.MergeSourceValuesContext) written).valueTupleList());
        }
        final PlanNode spelled = spelledMerge(merge, target, source, inserts, updates || deletes);
        final PlanNode join;
        if (spelled != null) {
            join = spelled;
        } else if (!inserts) {
            join = inner(source, target, PlanJoinKeys.none());
        } else if (updates || deletes) {
            join = outer(source, target, true, PlanJoinKeys.none());
        } else if (holdsFewer(source, target)) {
            join = operator("AntiJoin").over(source)
                .over(operator("Aggregate").hidden().over(joinFiltered(target, NONE)));
        } else {
            join = operator("AntiJoin").over(operator("Aggregate").over(target)).over(source);
        }
        return counted(counts).over(new PlanNode("Merge", Arrays.asList(object), null, NONE).over(join));
    }

    /**
     * A COPY: into a table, an Insert over the ExternalScan of the stage it loads; into a location, the Unload of the
     * table or the query it reads.
     */
    private PlanNode copied(final FrostlakeParser.CopyIntoStatementContext copy,
                            final Map<String, FrostlakeParser.SelectStatementContext> named) {
        if (copy.objectName() != null) {
            FrostlakeParser.StageRefContext stage = null;
            for (final FrostlakeParser.CopyIntoTableClauseContext clause : copy.copyIntoTableClause()) {
                if (clause.copySource() != null) {
                    stage = clause.copySource().stageRef() != null ? clause.copySource().stageRef()
                        : clause.copySource().copyTransformation() == null ? null
                            : clause.copySource().copyTransformation().stageRef();
                }
            }
            final String kind = stage == null ? null : stage.TILDE() != null ? "USER STAGE"
                : stage.PERCENT() != null ? "TABLE STAGE" : "INTERNAL STAGE";
            return counted(Arrays.asList("number of rows inserted")).over(new PlanNode("Insert",
                Arrays.asList(qualified(executor.resolveObjectName(copy.objectName()))), null, NONE)
                .over(new PlanNode("ExternalScan", NONE, null, kind == null ? NONE : Arrays.asList(kind))));
        }
        PlanNode read = null;
        for (final FrostlakeParser.CopyIntoStageClauseContext clause : copy.copyIntoStageClause()) {
            if (clause.copyTableSource() != null && clause.copyTableSource().selectStatement() != null) {
                read = queryPlan(clause.copyTableSource().selectStatement(), named);
            } else if (clause.copyTableSource() != null) {
                final String name = ParseTreeText.getQualifiedName(clause.copyTableSource().qualifiedName());
                final PlanNode viewed = viewPlan(name);
                read = viewed != null ? viewed : scan(qualified(name), null);
            }
        }
        final FrostlakeParser.StageRefContext to = copy.stageRef();
        final List<String> location = to == null ? NONE
            : to.TILDE() != null || to.PERCENT() != null ? Arrays.asList(ParseTreeText.getOriginalText(to))
                : Arrays.asList(ParseTreeText.getIdentifier(to.identifier(to.identifier().size() - 1)));
        return counted(Arrays.asList("rows_unloaded", "input_bytes", "output_bytes"))
            .over(new PlanNode("Unload", NONE, null, location).over(read));
    }
}
