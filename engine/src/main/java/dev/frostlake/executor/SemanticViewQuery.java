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

import dev.frostlake.metastore.model.SemanticExpression;
import dev.frostlake.metastore.model.SemanticExpressionKind;
import dev.frostlake.metastore.model.SemanticRelationship;
import dev.frostlake.metastore.model.SemanticTable;
import dev.frostlake.metastore.model.SemanticView;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSetColumn;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * Writes the query a {@code SEMANTIC_VIEW( … )} source stands for. The metrics of each logical table are aggregated
 * over that table's own rows, to which the rows the asked dimensions and the condition read are joined along the
 * view's relationships, from the table that holds the foreign key to the one it references: no row is counted twice.
 * Metrics of several tables are aggregated apart and put together by the dimensions. The condition is applied before
 * anything is aggregated.
 *
 * <p>Inside the query a fact or a dimension is a column {@code SV$E}<i>n</i> by its place in the view, an asked
 * dimension {@code SV$D}<i>n</i> and an aggregate {@code SV$A}<i>n</i>, so that no name of a table's own is met. The
 * refusals' wording is the engine's own.
 */
final class SemanticViewQuery {

    private final SemanticView view;
    private final QueryExecutor queryExecutor;
    private final Map<String, SemanticTable> tables = new LinkedHashMap<>();
    private final List<SemanticQueryColumn> columns = new ArrayList<>();
    /** The facts and dimensions asked for or read by the condition, by their place in the view. */
    private final Set<Integer> read = new LinkedHashSet<>();
    /** The aggregates of each logical table: their texts by their column. */
    private final Map<String, Map<String, String>> aggregates = new LinkedHashMap<>();
    private final Map<Integer, String> metricColumns = new LinkedHashMap<>();
    private String condition;

    private SemanticViewQuery(final SemanticView view, final QueryExecutor queryExecutor) {
        this.view = view;
        this.queryExecutor = queryExecutor;
        for (final SemanticTable table : view.getTables()) {
            tables.put(table.getAlias(), table);
        }
    }

    /**
     * The query in SQL.
     *
     * @param view          the semantic view
     * @param query         the source as written
     * @param queryExecutor the executor
     * @return a SELECT over the view's tables that answers the asked columns in their order
     */
    static String sql(final SemanticView view, final FrostlakeParser.SemanticViewQueryContext query,
                      final QueryExecutor queryExecutor) {
        final SemanticViewQuery planned = new SemanticViewQuery(view, queryExecutor);
        planned.read(query);
        return planned.written();
    }

    private static RuntimeException refusal(final String text) {
        return new RuntimeException(SqlCompilationError.of(text));
    }

    private static String quoted(final String name) {
        return SqlIdentifiers.spellCanonical(name);
    }

    private static String internal(final String kind, final int index) {
        return "\"SV$" + kind + index + "\"";
    }

    // ---- what is asked

    private void read(final FrostlakeParser.SemanticViewQueryContext query) {
        refuseSubqueries(query);
        final Set<String> clauses = new LinkedHashSet<>();
        for (final FrostlakeParser.SemanticQueryClauseContext clause : query.semanticQueryClause()) {
            final String word = clause.identifier().getText().toUpperCase(Locale.ROOT);
            if (!clauses.add(word)) {
                throw new RuntimeException(SqlCompilationError.of("syntax error line "
                    + clause.getStart().getLine() + " at position " + clause.getStart().getCharPositionInLine()
                    + " unexpected '" + clause.getStart().getText() + "'."));
            }
            for (final FrostlakeParser.SemanticQueryItemContext item : clause.semanticQueryItem()) {
                if (item.STAR() != null) {
                    addAll(word, SqlIdentifiers.canonical(item.identifier()));
                } else {
                    add(word, item);
                }
            }
        }
        if (clauses.contains("FACTS") && clauses.contains("METRICS")) {
            throw refusal("FACTS and METRICS cannot be specified in the same SEMANTIC_VIEW clause.");
        }
        if (query.whereClause() != null) {
            condition = rowLevel(query.whereClause().booleanExpr(), "WHERE", new LinkedHashSet<String>());
        }
        if (clauses.contains("FACTS") && clauses.contains("DIMENSIONS") && tablesRead().size() > 1) {
            throw refusal("The facts and dimensions of a SEMANTIC_VIEW clause that specifies both FACTS and"
                + " DIMENSIONS must belong to the same logical table.");
        }
    }

    /** A subquery would be read with the rights of the view's owner, and names nothing of the view. */
    private static void refuseSubqueries(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            throw refusal("Subqueries are not supported in a SEMANTIC_VIEW clause.");
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            refuseSubqueries(node.getChild(i));
        }
    }

    private void addAll(final String clause, final String table) {
        if (!tables.containsKey(table)) {
            throw refusal("invalid identifier '" + quoted(table) + "'");
        }
        for (int i = 0; i < view.getExpressions().size(); i++) {
            final SemanticExpression expression = view.getExpressions().get(i);
            if (table.equals(expression.getTable()) && !expression.isPrivateAccess()
                    && clause.equals(clauseOf(expression.getKind()))) {
                columns.add(new SemanticQueryColumn(clause, isMetric(expression) ? metric(i) : rowColumn(i),
                    expression.getName()));
            }
        }
    }

    private static String clauseOf(final SemanticExpressionKind kind) {
        return kind == SemanticExpressionKind.FACT ? "FACTS" : kind == SemanticExpressionKind.DIMENSION
            ? "DIMENSIONS" : "METRICS";
    }

    private static boolean isMetric(final SemanticExpression expression) {
        return expression.getKind() == SemanticExpressionKind.METRIC
            || expression.getKind() == SemanticExpressionKind.DERIVED_METRIC;
    }

    private void add(final String clause, final FrostlakeParser.SemanticQueryItemContext item) {
        final ParserRuleContext expression = item.booleanExpr();
        final boolean aliased = item.aliasName() != null || item.identifier() != null;
        if (aliased && "FACTS".equals(clause)) {
            final Token alias = item.AS() != null ? item.AS().getSymbol()
                : item.identifier().getStart();
            throw refusal("syntax error line " + alias.getLine() + " at position " + alias.getCharPositionInLine()
                + " unexpected '" + alias.getText() + "'.");
        }
        final Integer named = nameAlone(expression) == null ? null : find(nameAlone(expression), false);
        final String name;
        if (item.aliasName() != null) {
            name = SqlIdentifiers.canonicalText(item.aliasName().getText());
        } else if (aliased) {
            name = SqlIdentifiers.canonical(item.identifier());
        } else {
            name = named != null ? view.getExpressions().get(named).getName()
                : ParseTreeText.getOriginalText(expression).toUpperCase(Locale.ROOT);
        }
        final Set<String> of = new LinkedHashSet<>();
        final String text;
        if (!"METRICS".equals(clause)) {
            text = rowLevel(expression, clause, of);
            if (of.size() > 1) {
                throw refusal("The dimensions and facts of the expression '"
                    + ParseTreeText.getOriginalText(expression) + "' must belong to the same logical table.");
            }
        } else if (aggregates(expression)) {
            final String aggregated = rowLevel(expression, clause, of);
            if (of.size() != 1) {
                throw refusal("The dimensions and facts of the expression '"
                    + ParseTreeText.getOriginalText(expression) + "' must belong to the same logical table.");
            }
            text = aggregate(of.iterator().next(), aggregated);
        } else {
            text = overMetrics(expression, false);
        }
        columns.add(new SemanticQueryColumn(clause, text, name));
    }

    /** The name an expression is and nothing else, or null. */
    private static FrostlakeParser.QualifiedNameContext nameAlone(final ParseTree expression) {
        ParseTree node = expression;
        while (node.getChildCount() == 1 && !(node instanceof FrostlakeParser.QualifiedNameExprContext)) {
            node = node.getChild(0);
        }
        return node instanceof FrostlakeParser.QualifiedNameExprContext
            ? ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName() : null;
    }

    private boolean aggregates(final ParseTree node) {
        if (node instanceof FrostlakeParser.ExpressionContext
                && queryExecutor.hasAggregateFunctionInExpression((FrostlakeParser.ExpressionContext) node)) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (aggregates(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    // ---- names

    /**
     * The place in the view of the expression a name reads.
     *
     * @param name   the name, qualified by its logical table or alone
     * @param inside whether the view's own text reads it, which a private one may be
     */
    private Integer find(final FrostlakeParser.QualifiedNameContext name, final boolean inside) {
        final String[] parts = ParseTreeText.qualifiedNameParts(name);
        Integer found = null;
        for (int i = 0; i < view.getExpressions().size() && parts.length <= 2; i++) {
            final SemanticExpression expression = view.getExpressions().get(i);
            if (expression.getName().equals(parts[parts.length - 1])
                    && (parts.length == 1 || parts[0].equals(expression.getTable()))) {
                if (found != null) {
                    throw refusal("ambiguous column name '" + quoted(parts[parts.length - 1]) + "'");
                }
                found = Integer.valueOf(i);
            }
        }
        if (found == null) {
            throw refusal("invalid identifier '" + spelled(parts) + "'");
        }
        if (!inside && view.getExpressions().get(found).isPrivateAccess()) {
            throw refusal("'" + spelled(parts) + "' is private in semantic view " + quoted(view.getName())
                + " and cannot be queried.");
        }
        return found;
    }

    private static String spelled(final String[] parts) {
        final StringBuilder out = new StringBuilder();
        for (final String part : parts) {
            out.append(out.length() > 0 ? "." : "").append(quoted(part));
        }
        return out.toString();
    }

    private static void names(final ParseTree node, final List<FrostlakeParser.QualifiedNameContext> names) {
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            names.add(((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            names(node.getChild(i), names);
        }
    }

    /** An expression's text with each of its names replaced, in the order they stand. */
    private static String replaced(final ParserRuleContext expression,
                                   final List<FrostlakeParser.QualifiedNameContext> names, final List<String> with) {
        final StringBuilder out = new StringBuilder();
        int from = expression.getStart().getStartIndex();
        for (int i = 0; i < names.size(); i++) {
            final FrostlakeParser.QualifiedNameContext name = names.get(i);
            if (name.getStart().getStartIndex() > from) {
                out.append(expression.getStart().getInputStream()
                    .getText(Interval.of(from, name.getStart().getStartIndex() - 1)));
            }
            out.append(with.get(i));
            from = name.getStop().getStopIndex() + 1;
        }
        if (expression.getStop().getStopIndex() >= from) {
            out.append(expression.getStart().getInputStream()
                .getText(Interval.of(from, expression.getStop().getStopIndex())));
        }
        return out.toString();
    }

    private String rowColumn(final int index) {
        read.add(Integer.valueOf(index));
        return internal("E", index);
    }

    /** An expression over facts and dimensions, whose logical tables are told. */
    private String rowLevel(final ParserRuleContext expression, final String clause, final Set<String> of) {
        final List<FrostlakeParser.QualifiedNameContext> names = new ArrayList<>();
        names(expression, names);
        final List<String> with = new ArrayList<>();
        for (final FrostlakeParser.QualifiedNameContext name : names) {
            final int index = find(name, false).intValue();
            final SemanticExpression found = view.getExpressions().get(index);
            if (isMetric(found)) {
                throw refusal("Metric '" + quoted(found.getName()) + "' cannot be used in the "
                    + ("METRICS".equals(clause) ? "aggregation of a " : "") + clause + " clause.");
            }
            of.add(found.getTable());
            with.add(rowColumn(index));
        }
        if (!"METRICS".equals(clause) && aggregates(expression)) {
            throw refusal("Aggregate functions are not allowed in the " + clause + " clause of SEMANTIC_VIEW.");
        }
        return replaced(expression, names, with);
    }

    /** An expression over metrics, each read from the column its aggregate has. */
    private String overMetrics(final ParserRuleContext expression, final boolean inside) {
        final List<FrostlakeParser.QualifiedNameContext> names = new ArrayList<>();
        names(expression, names);
        final List<String> with = new ArrayList<>();
        for (final FrostlakeParser.QualifiedNameContext name : names) {
            final int index = find(name, inside).intValue();
            final SemanticExpression found = view.getExpressions().get(index);
            if (!isMetric(found)) {
                throw refusal("'" + quoted(found.getName())
                    + "' is no metric, and is read in the METRICS clause inside an aggregate function only.");
            }
            with.add(metric(index));
        }
        return replaced(expression, names, with);
    }

    /** A metric's text over the aggregates: its own column, or its expression over the metrics it reads. */
    private String metric(final int index) {
        final SemanticExpression metric = view.getExpressions().get(index);
        final FrostlakeParser.ExpressionContext expression = parsed(metric.getExpression());
        if (windows(expression)) {
            throw new RuntimeException("Unsupported feature 'window function metrics in SEMANTIC_VIEW'.");
        }
        if (metric.getTable() == null || !queryExecutor.hasAggregateFunctionInExpression(expression)) {
            return "(" + overMetrics(expression, true) + ")";
        }
        String column = metricColumns.get(Integer.valueOf(index));
        if (column == null) {
            column = aggregate(metric.getTable(), metric.getExpression());
            metricColumns.put(Integer.valueOf(index), column);
        }
        return column;
    }

    private static boolean windows(final ParseTree node) {
        if (node instanceof FrostlakeParser.OverClauseContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (windows(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    private String aggregate(final String table, final String text) {
        int count = 0;
        for (final Map<String, String> of : aggregates.values()) {
            count += of.size();
        }
        final String column = internal("A", count);
        Map<String, String> of = aggregates.get(table);
        if (of == null) {
            of = new LinkedHashMap<>();
            aggregates.put(table, of);
        }
        of.put(column, text);
        return column;
    }

    private FrostlakeParser.ExpressionContext parsed(final String expression) {
        final FrostlakeParser.ExprItemContext item = (FrostlakeParser.ExprItemContext) queryExecutor
            .parseSelectStatement("SELECT " + expression).selectOperand(0).selectClause().selectList().selectItem(0);
        return ((FrostlakeParser.ValueExprContext) item.booleanExpr()).expression();
    }

    // ---- the SQL

    private Set<String> tablesRead() {
        final Set<String> of = new LinkedHashSet<>();
        for (final Integer index : read) {
            of.add(view.getExpressions().get(index).getTable());
        }
        return of;
    }

    private String written() {
        final List<String> dimensions = new ArrayList<>();
        for (final SemanticQueryColumn column : columns) {
            if ("DIMENSIONS".equals(column.clause)) {
                dimensions.add(column.text);
            }
        }
        boolean facts = false;
        for (final SemanticQueryColumn column : columns) {
            facts |= "FACTS".equals(column.clause);
        }
        final StringBuilder items = new StringBuilder();
        int dimension = 0;
        for (final SemanticQueryColumn column : columns) {
            final String text;
            if ("DIMENSIONS".equals(column.clause)) {
                text = aggregates.isEmpty() ? column.text : internal("D", dimension);
                dimension++;
            } else {
                text = facts && !dimensions.isEmpty() ? "ANY_VALUE(" + column.text + ")" : column.text;
            }
            items.append(items.length() > 0 ? ", " : "").append(text).append(" AS ").append(quoted(column.name));
        }
        if (columns.isEmpty()) {
            throw refusal("No column is selected by the SEMANTIC_VIEW clause.");
        }
        if (!aggregates.isEmpty()) {
            return "SELECT " + items + " FROM " + aggregated(dimensions);
        }
        final String rows = joined(startOf(tablesRead()));
        if (!facts) {
            return "SELECT DISTINCT " + items + " FROM " + rows;
        }
        return "SELECT " + items + " FROM " + rows
            + (dimensions.isEmpty() ? "" : " GROUP BY " + String.join(", ", dimensions));
    }

    /** The aggregates of every logical table by the dimensions, those of several tables put together by them. */
    private String aggregated(final List<String> dimensions) {
        String together = null;
        final StringBuilder kept = new StringBuilder();
        for (final Map.Entry<String, Map<String, String>> of : aggregates.entrySet()) {
            final StringBuilder part = new StringBuilder("(SELECT ");
            String separator = "";
            final StringBuilder grouping = new StringBuilder();
            for (int i = 0; i < dimensions.size(); i++) {
                part.append(separator).append(dimensions.get(i)).append(" AS ").append(internal("D", i));
                grouping.append(i == 0 ? " GROUP BY " : ", ").append(i + 1);
                separator = ", ";
            }
            final StringBuilder own = new StringBuilder();
            for (final Map.Entry<String, String> aggregate : of.getValue().entrySet()) {
                part.append(separator).append(aggregate.getValue()).append(" AS ").append(aggregate.getKey());
                own.append(", ").append(aggregate.getKey());
                separator = ", ";
            }
            part.append(" FROM ").append(joined(of.getKey())).append(grouping).append(')');
            if (together == null) {
                together = part + " AS \"SV$L\"";
            } else if (dimensions.isEmpty()) {
                together = together + " CROSS JOIN " + part + " AS \"SV$R" + of.getKey().replace("\"", "\"\"") + "\"";
            } else {
                final StringBuilder both = new StringBuilder("(SELECT ");
                final StringBuilder on = new StringBuilder();
                for (int i = 0; i < dimensions.size(); i++) {
                    final String column = internal("D", i);
                    both.append(i == 0 ? "" : ", ").append("COALESCE(\"SV$L\".").append(column)
                        .append(", \"SV$R\".").append(column).append(") AS ").append(column);
                    on.append(i == 0 ? "" : " AND ").append("\"SV$L\".").append(column)
                        .append(" IS NOT DISTINCT FROM \"SV$R\".").append(column);
                }
                together = both.append(kept).append(own).append(" FROM ").append(together)
                    .append(" FULL OUTER JOIN ").append(part).append(" AS \"SV$R\" ON ").append(on)
                    .append(") AS \"SV$L\"").toString();
            }
            kept.append(own);
        }
        return together;
    }

    /** The logical table whose rows reach those of all the others, where no metric says which table is counted. */
    private String startOf(final Set<String> wanted) {
        for (final String table : wanted) {
            boolean reaches = true;
            for (final String other : wanted) {
                reaches &= table.equals(other) || !paths(table, other).isEmpty();
            }
            if (reaches) {
                return table;
            }
        }
        if (wanted.isEmpty()) {
            return view.getTables().get(0).getAlias();
        }
        throw refusal("The logical tables " + String.join(", ", wanted) + " are not related in semantic view "
            + quoted(view.getName()) + ".");
    }

    /** Every way from a table along its foreign keys to another one. */
    private List<List<SemanticRelationship>> paths(final String from, final String to) {
        final List<List<SemanticRelationship>> found = new ArrayList<>();
        final Set<String> passed = new LinkedHashSet<>();
        passed.add(from);
        follow(from, to, new ArrayList<SemanticRelationship>(), passed, found);
        return found;
    }

    private void follow(final String from, final String to, final List<SemanticRelationship> path,
                        final Set<String> passed, final List<List<SemanticRelationship>> found) {
        for (final SemanticRelationship relationship : view.getRelationships()) {
            final String next = relationship.getRefTable();
            if (!relationship.getTable().equals(from) || passed.contains(next)) {
                continue;
            }
            path.add(relationship);
            if (next.equals(to)) {
                found.add(new ArrayList<>(path));
            } else {
                passed.add(next);
                follow(next, to, path, passed, found);
                passed.remove(next);
            }
            path.remove(path.size() - 1);
        }
    }

    /** The rows of a table with the columns the query reads of the others joined to them, under the condition. */
    private String joined(final String start) {
        final Set<SemanticRelationship> along = new LinkedHashSet<>();
        for (final String table : tablesRead()) {
            if (table.equals(start)) {
                continue;
            }
            final List<List<SemanticRelationship>> paths = paths(start, table);
            if (paths.isEmpty()) {
                throw refusal("The logical table " + quoted(table) + " is not related to the logical table "
                    + quoted(start) + " at an equal or lower level of granularity in semantic view "
                    + quoted(view.getName()) + ".");
            }
            if (paths.size() > 1) {
                throw refusal("The logical table " + quoted(table) + " is related to the logical table "
                    + quoted(start) + " in more than one way in semantic view " + quoted(view.getName()) + ".");
            }
            along.addAll(paths.get(0));
        }
        final StringBuilder items = new StringBuilder("SELECT ").append(quoted(start)).append(".*");
        for (final Integer index : read) {
            final String table = view.getExpressions().get(index).getTable();
            if (!table.equals(start)) {
                items.append(", ").append(quoted(table)).append('.').append(internal("E", index));
            }
        }
        final StringBuilder from = new StringBuilder(rows(start));
        for (final SemanticRelationship relationship : along) {
            from.append(" LEFT OUTER JOIN ").append(rows(relationship.getRefTable())).append(" ON ");
            for (int i = 0; i < relationship.getForeignKey().size(); i++) {
                from.append(i == 0 ? "" : " AND ").append(quoted(relationship.getTable())).append('.')
                    .append(quoted(relationship.getForeignKey().get(i))).append(" = ")
                    .append(quoted(relationship.getRefTable())).append('.')
                    .append(quoted(relationship.getRefKey().get(i)));
            }
        }
        return "(" + items + " FROM " + from + (condition == null ? "" : " WHERE " + condition) + ") AS "
            + quoted(start);
    }

    /**
     * A logical table's rows with the facts and dimensions the query reads: under their own names where the view's
     * other expressions read them so, and under their internal ones.
     */
    private String rows(final String alias) {
        final SemanticTable table = tables.get(alias);
        final String[] relation = {quoted(table.getDatabaseName()) + "." + quoted(table.getSchemaName()) + "."
            + quoted(table.getTableName()) + " AS " + quoted(alias)};
        final Set<String> own = new LinkedHashSet<>();
        for (final ResultSetColumn column
                : queryExecutor.executeUnrecorded("SELECT * FROM " + relation[0] + " LIMIT 0").get(0).getColumns()) {
            own.add(column.getName());
        }
        final Set<Integer> layered = new LinkedHashSet<>();
        final StringBuilder asked = new StringBuilder();
        for (final Integer index : read) {
            final SemanticExpression expression = view.getExpressions().get(index);
            if (alias.equals(expression.getTable())) {
                layer(parsed(expression.getExpression()), alias, own, layered, relation);
                asked.append(", ").append(expression.getExpression()).append(" AS ").append(internal("E", index));
            }
        }
        final Map<String, String> of = aggregates.get(alias);
        if (of != null) {
            for (final String text : of.values()) {
                layer(parsed(text), alias, own, layered, relation);
            }
        }
        return asked.length() == 0 ? relation[0] : "(SELECT " + quoted(alias) + ".*" + asked + " FROM "
            + relation[0] + ") AS " + quoted(alias);
    }

    /** Puts under the relation's columns the facts and dimensions of the table an expression reads by their names. */
    private void layer(final ParseTree expression, final String alias, final Set<String> own,
                       final Set<Integer> layered, final String[] relation) {
        final List<FrostlakeParser.QualifiedNameContext> names = new ArrayList<>();
        names(expression, names);
        for (final FrostlakeParser.QualifiedNameContext name : names) {
            final String[] parts = ParseTreeText.qualifiedNameParts(name);
            // A field of a column reads the column: its name is the part after the table's, or the first.
            final String read = parts.length > 1 && parts[0].equals(alias) ? parts[1] : parts[0];
            for (int i = 0; i < view.getExpressions().size(); i++) {
                final SemanticExpression found = view.getExpressions().get(i);
                if (!alias.equals(found.getTable()) || isMetric(found) || !found.getName().equals(read)
                        || own.contains(read) || !layered.add(Integer.valueOf(i))) {
                    continue;
                }
                layer(parsed(found.getExpression()), alias, own, layered, relation);
                relation[0] = "(SELECT " + quoted(alias) + ".*, " + found.getExpression() + " AS "
                    + quoted(found.getName()) + " FROM " + relation[0] + ") AS " + quoted(alias);
            }
        }
    }
}
