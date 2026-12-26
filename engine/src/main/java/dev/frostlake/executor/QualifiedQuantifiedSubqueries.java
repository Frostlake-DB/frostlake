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

import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The memberships and quantified comparisons live cannot evaluate over a query whose own SELECT filters its rows by a
 * QUALIFY: the window filter cannot be turned into the join such a comparison is planned as. Over a query that reads
 * nothing of the outer row and is not proven to read no row, with no LIMIT or FETCH, {@code k = ALL (SELECT k FROM nn
 * QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0)} is "Unsupported subquery type cannot be evaluated", placed at the
 * quantifier, and a NOT IN or an IN at its query's SELECT. Every quantifier, IN and NOT IN, a ROW's among them, is
 * refused in a WHERE, a join's ON or a HAVING, under a NOT or an OR too; as a value — a select item, an ORDER BY key
 * — all but a positive IN or {@code = ANY} of one value, which is answered (live-verified).
 *
 * <p>Spared are a subject that reads no column, a query whose QUALIFY stands in a relation it reads or in an operand of
 * a set operation, a correlated query, and a statement whose FROM reads at most one row (see
 * {@link CorrelationPlanJudgement}), which runs the query once per row. Every other select of a statement — a
 * subquery's, a derived table's, a common table expression's — is judged alike (see {@link #blockRefusal}), and a ROW
 * NOT IN whose query names one column twice is refused for the name (see {@link #duplicateNameRefusal}).
 */
final class QualifiedQuantifiedSubqueries {

    /** Set while the subqueries of a query whose WHERE folds to FALSE compile, whose own blocks it spares. */
    private static final ThreadLocal<Boolean> SPARED = new ThreadLocal<Boolean>();

    private final CorrelatedSubqueryRule rule;

    /**
     * @param rule the rule that tells whether a query reads the outer row and whether it reads any row
     */
    QualifiedQuantifiedSubqueries(final CorrelatedSubqueryRule rule) {
        this.rule = rule;
    }

    /**
     * Whether a join's ON of a select holds a membership or a quantified comparison over a query whose own SELECT
     * filters by a QUALIFY, which only this judgement reads there.
     *
     * @param clause the select
     * @return whether one is held
     */
    static boolean joinHoldsAny(final FrostlakeParser.SelectClauseContext clause) {
        if (clause.tableExpression() == null) {
            return false;
        }
        final List<ParserRuleContext> found = new ArrayList<>();
        for (final FrostlakeParser.JoinClauseContext join : clause.tableExpression().joinClause()) {
            collect(join.booleanExpr(), found);
        }
        for (final ParserRuleContext node : found) {
            final FrostlakeParser.SelectStatementContext query = NullableAntiJoins.queryOf(node);
            if (query != null && qualifiesItsRows(query)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The first membership or quantified comparison of a select that live cannot evaluate, or null: those of the
     * select list, the joins' ONs, the WHERE, the HAVING and the ORDER BY, outside any nested query.
     *
     * @param clause    the select
     * @param statement the statement the select is the one operand of, or null
     * @return the node refused, or null
     */
    ParserRuleContext refused(final FrostlakeParser.SelectClauseContext clause,
                              final FrostlakeParser.SelectStatementContext statement) {
        return refused(clause, statement, true);
    }

    /**
     * {@link #refused(FrostlakeParser.SelectClauseContext, FrostlakeParser.SelectStatementContext)}, where a positive
     * IN or {@code = ANY} of one value standing as a value is answered only in a statement's own select, a derived
     * table's or a common table expression's: in a subquery's select it is refused as every other form is.
     *
     * @param valuesAnswered whether such a membership standing as a value is answered
     */
    private ParserRuleContext refused(final FrostlakeParser.SelectClauseContext clause,
                                      final FrostlakeParser.SelectStatementContext statement,
                                      final boolean valuesAnswered) {
        final List<ParserRuleContext> values = new ArrayList<>();
        for (final FrostlakeParser.SelectItemContext item : clause.selectList().selectItem()) {
            collect(item, values);
        }
        final List<ParserRuleContext> filters = new ArrayList<>();
        if (clause.tableExpression() != null) {
            for (final FrostlakeParser.JoinClauseContext join : clause.tableExpression().joinClause()) {
                collect(join.booleanExpr(), filters);
            }
        }
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        if (where != null) {
            collect(where, filters);
        }
        if (clause.havingClause() != null) {
            collect(clause.havingClause(), filters);
        }
        final List<ParserRuleContext> keys = new ArrayList<>();
        if (statement != null && statement.orderByClause() != null && statement.selectOperand().size() == 1) {
            collect(statement.orderByClause(), keys);
        }
        values.addAll(keys);
        for (final ParserRuleContext node : values) {
            if (!(valuesAnswered && answeredAsValue(node) && !conditionOfAnAggregate(node)) && refusedOver(node)) {
                return node;
            }
        }
        for (final ParserRuleContext node : filters) {
            if (refusedOver(node)) {
                return node;
            }
        }
        return null;
    }

    /**
     * Enters the compilation of a query's subqueries: under a WHERE that folds to FALSE, none of their blocks is
     * refused, {@code SELECT (SELECT COUNT(*) FROM nn WHERE nn.k IN (SELECT k FROM nn QUALIFY …)) FROM p WHERE 1 = 0}
     * answers no row where the same query without the WHERE is refused (live-verified).
     *
     * @param where the query's WHERE, or null
     * @return what to put back with {@link #endCompiling}
     */
    static Boolean beginCompiling(final QueryExecutor executor, final FrostlakeParser.WhereClauseContext where) {
        final Boolean previous = SPARED.get();
        if (where != null && ViewExpansionJudgement.foldsFalse(executor, where.booleanExpr())) {
            SPARED.set(Boolean.TRUE);
        }
        return previous;
    }

    static void endCompiling(final Boolean previous) {
        if (previous == null) {
            SPARED.remove();
        } else {
            SPARED.set(previous);
        }
    }

    /**
     * The refusal of a select that no judgement of its statement reads (see {@link CorrelationPlanJudgement#of}) —
     * a subquery's, a derived table's, a common table expression's, an operand of a set operation — over a FROM of
     * catalog tables that may read more than one row, or null. Each is judged as a statement of its own:
     * {@code SELECT id, (SELECT COUNT(*) FROM nn WHERE nn.k IN (SELECT k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY
     * k) > 0)) FROM p} is refused at the IN's query, as is the same IN in an EXISTS, a derived table or a common table
     * expression; a subquery's {@code SELECT nn.k IN (…) FROM nn} is refused too, where a statement's own is answered;
     * a FROM of one row spares it (all live-verified).
     *
     * @param executor  the executor
     * @param clause    the select
     * @param statement the statement the select is an operand of
     * @param subquery  whether the select is a subquery's own, compiled for the query around it
     * @param enclosingNames the names the query around a subquery offers it, upper-cased; null or empty for none. A
     *                       subquery reading one is refused at its own SELECT: {@code (SELECT COUNT(*) FROM nn WHERE
     *                       nn.k > p.id AND nn.k IN (…))}
     * @return the refusal, or null
     */
    static RuntimeException blockRefusal(final QueryExecutor executor, final FrostlakeParser.SelectClauseContext clause,
                                         final FrostlakeParser.SelectStatementContext statement,
                                         final boolean subquery, final Set<String> enclosingNames) {
        if (clause.tableExpression() == null || !clause.tableExpression().joinClause().isEmpty()
                || subquery && SPARED.get() != null) {
            return null;
        }
        final QualifiedQuantifiedSubqueries judged =
            new QualifiedQuantifiedSubqueries(new CorrelatedSubqueryRule(executor, new HashSet<String>()));
        if (!judged.readsMoreThanOneRow(clause.tableExpression().tableReference())) {
            return null;
        }
        final ParserRuleContext refused = judged.refused(clause,
            statement != null && statement.selectOperand().size() == 1 ? statement : null, !subquery);
        if (refused == null) {
            return null;
        }
        if (subquery && statement != null && enclosingNames != null && !enclosingNames.isEmpty()
                && new CorrelatedSubqueryRule(executor, enclosingNames).readsOuterName(statement)) {
            // A subquery reading the row around it is refused itself, at its SELECT (live-verified).
            return new RuntimeException(NullableAntiJoins.placed(statement.getStart()).getMessage());
        }
        // Not an UnsupportedSubqueryException: a subquery's compilation hands this one to the statement around it,
        // which is refused for it whatever rows reach the subquery.
        return new RuntimeException(NullableAntiJoins.placed(NullableAntiJoins.anchor(refused)).getMessage());
    }

    /**
     * Whether a FROM of catalog tables named as written may read more than one row: one of them is not known to hold
     * at most one. False for a FROM holding anything else.
     */
    private boolean readsMoreThanOneRow(final List<FrostlakeParser.TableReferenceContext> references) {
        boolean more = false;
        for (final FrostlakeParser.TableReferenceContext reference : references) {
            final FrostlakeParser.TableSourceContext source = reference.tableSource();
            if (source == null || source.tableQualifiedName() == null || source.timeTravelClause() != null
                    || reference.LATERAL() != null || reference.identifierList() != null
                    || reference.pivotClause() != null || reference.unpivotClause() != null
                    || reference.matchRecognizeClause() != null || reference.sampleClause() != null) {
                return false;
            }
            final long rows = rule.storedRowsOf(source);
            more |= rows < 0 || rows > 1;
        }
        return more;
    }

    /**
     * The refusal of the first ROW NOT IN a select holds, outside any nested query, that is planned as an anti-join
     * aware of NULLs and whose query's items carry one name twice: {@code (k, id) NOT IN (SELECT k, k FROM nn)} is
     * {@code duplicate column name 'K'}, in a select list and in a WHERE, ahead of any refusal of the query's shape,
     * and {@code SELECT 1, 1} names {@code '1'} twice. Such a plan is made where a place of the ROW reads a column
     * holding a NULL and the query reads nothing of the outer row once the statistics settle its filters: {@code
     * (id, id) NOT IN (SELECT 1, 1)} over ids holding no NULL, {@code (NULL, 1) NOT IN (SELECT 1, 1)}, a correlated
     * query, a ROW IN and a ROW {@code = ANY} are answered (all live-verified). Null where there is none.
     *
     * @param executor  the executor
     * @param clause    the select
     * @param statement the statement the select is an operand of, or null
     * @param relations the select's FROM relations keyed by the name it gives each; null or empty for none
     * @return the refusal, or null
     */
    static RuntimeException duplicateNameRefusal(final QueryExecutor executor,
                                                 final FrostlakeParser.SelectClauseContext clause,
                                                 final FrostlakeParser.SelectStatementContext statement,
                                                 final Map<String, Table> relations) {
        if (relations == null || relations.isEmpty()) {
            return null;
        }
        final List<ParserRuleContext> found = new ArrayList<>();
        collect(clause.selectList(), found);
        if (clause.tableExpression() != null) {
            for (final FrostlakeParser.JoinClauseContext join : clause.tableExpression().joinClause()) {
                collect(join.booleanExpr(), found);
            }
        }
        collect(ParseTreeText.getWhereClause(clause), found);
        collect(clause.havingClause(), found);
        if (statement != null && statement.selectOperand().size() == 1) {
            collect(statement.orderByClause(), found);
        }
        CorrelatedSubqueryRule rule = null;
        final StoredColumnValues stored = new StoredColumnValues(executor);
        for (final ParserRuleContext node : found) {
            if (!(node instanceof FrostlakeParser.TupleInSubqueryExprContext)
                    || ((FrostlakeParser.TupleInSubqueryExprContext) node).NOT() == null) {
                continue;
            }
            final FrostlakeParser.TupleInSubqueryExprContext row = (FrostlakeParser.TupleInSubqueryExprContext) node;
            final FrostlakeParser.SelectClauseContext query = CorrelatedSubqueryRule.mainClause(row.selectStatement());
            if (query == null || !placeHoldsNull(row, relations, stored)) {
                continue;
            }
            if (rule == null) {
                rule = new CorrelatedSubqueryRule(executor, namesOf(relations), relations);
            }
            if (!rule.readsNoOuterName(row.selectStatement())) {
                continue;
            }
            final Set<String> seen = new HashSet<>();
            for (final FrostlakeParser.SelectItemContext item : query.selectList().selectItem()) {
                final String name = itemName(item);
                if (name != null && !seen.add(name)) {
                    return new RuntimeException(SqlCompilationError.of("duplicate column name '" + name + "'"));
                }
            }
        }
        return null;
    }

    /** Whether a place of a ROW reads bare a column of the select's relations some stored row of which is NULL. */
    private static boolean placeHoldsNull(final FrostlakeParser.TupleInSubqueryExprContext row,
                                          final Map<String, Table> relations, final StoredColumnValues stored) {
        for (final FrostlakeParser.ExpressionContext place : row.rowElements().expression()) {
            if (!(place instanceof FrostlakeParser.QualifiedNameExprContext)) {
                continue;
            }
            final FrostlakeParser.QualifiedNameContext name =
                ((FrostlakeParser.QualifiedNameExprContext) place).qualifiedName();
            final List<String> parts = new ArrayList<>();
            parts.add(SqlIdentifiers.canonicalText(name.nameStartPart().getText()));
            for (final FrostlakeParser.NamePartContext part : name.namePart()) {
                parts.add(SqlIdentifiers.canonicalText(part.getText()));
            }
            final String column = parts.get(parts.size() - 1);
            Table owner = null;
            if (parts.size() > 1) {
                final String qualifier = parts.get(parts.size() - 2);
                for (final Map.Entry<String, Table> relation : relations.entrySet()) {
                    if (relation.getKey().equalsIgnoreCase(qualifier)) {
                        owner = relation.getValue();
                    }
                }
            } else {
                for (final Table relation : new HashSet<>(relations.values())) {
                    if (relation.hasColumn(column)) {
                        if (owner != null) {
                            owner = null;
                            break;
                        }
                        owner = relation;
                    }
                }
            }
            if (owner != null && Boolean.TRUE.equals(stored.holdsNull(owner, column))) {
                return true;
            }
        }
        return false;
    }

    /** The names a select's relations offer, upper-cased: each column bare and qualified by its relation's name. */
    private static Set<String> namesOf(final Map<String, Table> relations) {
        final Set<String> names = new HashSet<>();
        for (final Map.Entry<String, Table> relation : relations.entrySet()) {
            for (final TableColumn column : relation.getValue().getColumns()) {
                final String columnName = column.getName().toUpperCase(Locale.ROOT);
                names.add(columnName);
                names.add(relation.getKey().toUpperCase(Locale.ROOT) + "." + columnName);
                names.add(relation.getValue().getName().toUpperCase(Locale.ROOT) + "." + columnName);
            }
        }
        return names;
    }

    /**
     * The name an item gives its column where it is an alias, a column read bare or an integer written alone, else
     * null.
     */
    private static String itemName(final FrostlakeParser.SelectItemContext item) {
        if (!(item instanceof FrostlakeParser.ExprItemContext)) {
            return null;
        }
        final FrostlakeParser.ExprItemContext named = (FrostlakeParser.ExprItemContext) item;
        final ParserRuleContext alias = named.aliasName() != null ? named.aliasName()
            : named.identifier() != null ? named.identifier() : named.bareAliasWord();
        if (alias != null) {
            return SqlIdentifiers.canonicalText(alias.getText());
        }
        final ParseTree value = named.booleanExpr() instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) named.booleanExpr()).expression() : null;
        if (value instanceof FrostlakeParser.LiteralExprContext
                && ((FrostlakeParser.LiteralExprContext) value).getStart().getType() == FrostlakeParser.INTEGER_LITERAL
                && ((FrostlakeParser.LiteralExprContext) value).getStart()
                    == ((FrostlakeParser.LiteralExprContext) value).getStop()) {
            // An integer written alone is named by its digits.
            return ((FrostlakeParser.LiteralExprContext) value).getStart().getText();
        }
        if (!(value instanceof FrostlakeParser.QualifiedNameExprContext)) {
            return null;
        }
        final FrostlakeParser.QualifiedNameContext name =
            ((FrostlakeParser.QualifiedNameExprContext) value).qualifiedName();
        final int parts = name.namePart().size();
        return SqlIdentifiers.canonicalText(parts == 0 ? name.nameStartPart().getText()
            : name.namePart(parts - 1).getText());
    }

    /** Whether the query a node reads is one live cannot evaluate it over. */
    private boolean refusedOver(final ParserRuleContext node) {
        final FrostlakeParser.SelectStatementContext query = NullableAntiJoins.queryOf(node);
        return query != null && qualifiesItsRows(query) && readsAColumn(subjectOf(node))
            && rule.readsNoOuterName(query) && !rule.provesNoRow(query);
    }

    /**
     * Whether a membership is a condition an aggregate counts by: COUNT_IF's argument, or one inside an IFF within an
     * aggregate call. {@code COUNT_IF(k IN (…))} and {@code SUM(IFF(k IN (…), 1, 0))} are refused, where {@code MAX(k
     * IN (…))} is answered (live-verified).
     */
    private boolean conditionOfAnAggregate(final ParserRuleContext node) {
        boolean chosenBy = false;
        for (ParseTree at = node.getParent(); at != null; at = at.getParent()) {
            if (at instanceof FrostlakeParser.SelectItemContext
                    || at instanceof FrostlakeParser.SelectStatementContext) {
                return false;
            }
            if (!(at instanceof FrostlakeParser.FunctionCallExprContext)) {
                continue;
            }
            final String name = ((FrostlakeParser.FunctionCallExprContext) at).functionName().getText();
            if ("COUNT_IF".equalsIgnoreCase(name) || chosenBy && rule.isAggregateCall(at)) {
                return true;
            }
            chosenBy |= "IFF".equalsIgnoreCase(name);
        }
        return false;
    }

    /** Whether a node standing as a value is answered: a positive IN or {@code = ANY} of one value. */
    private static boolean answeredAsValue(final ParserRuleContext node) {
        if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            return ((FrostlakeParser.InSubqueryExprContext) node).NOT() == null;
        }
        if (node instanceof FrostlakeParser.QuantifiedComparisonExprContext) {
            final FrostlakeParser.QuantifiedComparisonExprContext quantified =
                (FrostlakeParser.QuantifiedComparisonExprContext) node;
            return quantified.quantifier().ALL() == null && quantified.op.getType() == FrostlakeParser.EQ
                && !(quantified.expression(0) instanceof FrostlakeParser.RowExprContext);
        }
        return false;
    }

    /**
     * Whether a query's own SELECT filters by a QUALIFY: one operand, no LIMIT or FETCH, its SELECT holding the
     * QUALIFY, in parentheses or not.
     */
    private static boolean qualifiesItsRows(final FrostlakeParser.SelectStatementContext query) {
        if (query.selectOperand().size() != 1 || query.limitClause() != null || query.fetchClause() != null) {
            return false;
        }
        final FrostlakeParser.SelectOperandContext operand = query.selectOperand(0);
        if (operand.selectStatement() != null) {
            return qualifiesItsRows(operand.selectStatement());
        }
        return operand.selectClause() != null && operand.selectClause().qualifyClause() != null;
    }

    /** What a node compares with its query's rows. */
    private static ParseTree subjectOf(final ParserRuleContext node) {
        if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            return ((FrostlakeParser.InSubqueryExprContext) node).expression();
        }
        if (node instanceof FrostlakeParser.TupleInSubqueryExprContext) {
            return ((FrostlakeParser.TupleInSubqueryExprContext) node).rowElements();
        }
        return ((FrostlakeParser.QuantifiedComparisonExprContext) node).expression(0);
    }

    /** Whether an expression reads a column, outside any query it holds. */
    private static boolean readsAColumn(final ParseTree node) {
        if (node == null || node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (readsAColumn(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /** The memberships and quantified comparisons over a query a node holds outside any nested query. */
    private static void collect(final ParseTree node, final List<ParserRuleContext> into) {
        if (node == null || node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (node instanceof FrostlakeParser.InSubqueryExprContext
                || node instanceof FrostlakeParser.TupleInSubqueryExprContext
                || node instanceof FrostlakeParser.QuantifiedComparisonExprContext
                    && ((FrostlakeParser.QuantifiedComparisonExprContext) node).selectStatement() != null) {
            into.add((ParserRuleContext) node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collect(node.getChild(i), into);
        }
    }
}
