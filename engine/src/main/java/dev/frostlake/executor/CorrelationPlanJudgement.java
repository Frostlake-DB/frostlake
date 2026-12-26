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

import dev.frostlake.executor.expressions.BinaryOperationExpression;
import dev.frostlake.executor.expressions.BinaryOperator;
import dev.frostlake.executor.expressions.CaseExpression;
import dev.frostlake.executor.expressions.CastExpression;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.ExpressionSource;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.PlannedCorrelations;
import dev.frostlake.executor.expressions.SourcePosition;
import dev.frostlake.executor.expressions.SqlFunctionArgument;
import dev.frostlake.executor.expressions.SubqueryAnchor;
import dev.frostlake.executor.expressions.SubqueryExpression;
import dev.frostlake.executor.expressions.UnaryOperationExpression;
import dev.frostlake.executor.expressions.UnsupportedSubqueryException;
import dev.frostlake.executor.expressions.WhenClause;
import dev.frostlake.executor.expressions.WindowFunctionExpression;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.View;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.StatementReadSet;
import dev.frostlake.types.ArrayType;
import dev.frostlake.types.DataType;
import dev.frostlake.types.MapType;
import dev.frostlake.types.ObjectType;
import dev.frostlake.types.VariantType;
import dev.frostlake.values.RelationStatistics;
import dev.frostlake.values.ValueRange;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The correlated subqueries live refuses as it plans a statement, before any row exists. Live judges a
 * correlated subquery (see {@link CorrelatedSubqueryRule}, which tells the shapes judged) when it compiles the
 * statement, so a filter, a LIMIT, a HAVING or a QUALIFY that leaves no row for the subquery to read does not spare
 * it: {@code SELECT id, (SELECT v FROM g WHERE g.id = fz.id) FROM fz WHERE 1 = 0} is refused, and so are
 * {@code … LIMIT 0} and {@code … WHERE id = 6} over ids 5 and 7. Only a scan the planner prunes first
 * spares it:
 *
 * <ul>
 *   <li>a WHERE holding a {@code FALSE} or {@code NULL} literal among its top-level conjuncts;</li>
 *   <li>a WHERE conjunct, or an inner join's ON conjunct, that reads the columns of one table and that the
 *       table's statistics prove false of every row (see {@link CountStatisticsBound}):
 *       {@code WHERE id > 100}, but neither {@code WHERE 1 = 0}, which reads no column, nor
 *       {@code WHERE id = 6}, which the least and the greatest id cannot settle;</li>
 *   <li>tables of at most one row each, which live reads row by row instead of planning a join.</li>
 * </ul>
 *
 * <p>An outer join's NULL-extended rows are not the table's, so beside one only the literal rule prunes. A
 * WHERE whose own constant conjunct folds to FALSE or NULL ({@code 1 = 0 AND …}) keeps the select list's
 * subqueries but drops the ones it holds itself. The refusal names the first refused subquery in clause
 * order — the select list, the WHERE, HAVING, QUALIFY, ORDER BY — and waits for the rest of the statement:
 * live reports it after a predicate's type, an argument's type or another subquery's own refusal. A pruned
 * WHERE holding a subquery is not evaluated at all, since no row passes it.
 *
 * <p>A subquery reading the outer row through a table function is spared by neither: live reads it row by
 * row only over a relation of exactly one row whose scan it does not prune, so over an empty table, and
 * under {@code WHERE FALSE} or {@code WHERE id > 100} over a one-row one, it is refused.
 *
 * <p>A statement over catalog tables is judged here, and one over a derived relation — a subquery, a CTE or
 * a view — that passes the columns of one catalog table through, which live plans as the query over that
 * table: {@code … FROM (SELECT * FROM fz WHERE 1 = 0) fz} and {@code … FROM (SELECT * FROM fz LIMIT 0) fz}
 * are refused. The derived relation's own WHERE prunes as the statement's does, and over one the statement's
 * constant conjunct folding to FALSE and its {@code LIMIT 0} prune too — the latter while the relation has
 * no limit of its own (live-verified). Any other derived relation, a table function or a query run for an
 * outer row keeps the judgement a row makes when it first reaches the subquery.
 */
public final class CorrelationPlanJudgement {

    private static final Set<String> CONDITIONAL_CALLS = new HashSet<>(Arrays.asList(
        "COALESCE", "DECODE", "IFF", "IFNULL", "NVL", "NVL2"));

    /** What {@link #folded} answers for an operand that is no constant. */
    private static final Object NOT_CONSTANT = new Object();

    /** The operators whose value is NULL whenever an operand is. */
    private static final Set<Integer> NULL_PROPAGATING_OPERATORS = new HashSet<>(Arrays.asList(
        Integer.valueOf(FrostlakeLexer.PLUS), Integer.valueOf(FrostlakeLexer.MINUS), Integer.valueOf(FrostlakeLexer.STAR),
        Integer.valueOf(FrostlakeLexer.SLASH), Integer.valueOf(FrostlakeLexer.PERCENT),
        Integer.valueOf(FrostlakeLexer.PIPE_PIPE), Integer.valueOf(FrostlakeLexer.EQ), Integer.valueOf(FrostlakeLexer.NEQ),
        Integer.valueOf(FrostlakeLexer.LT), Integer.valueOf(FrostlakeLexer.GT), Integer.valueOf(FrostlakeLexer.LTE),
        Integer.valueOf(FrostlakeLexer.GTE)));

    /** The calls over constants that may fold to NULL. */
    private static final Set<String> NULL_DECIDING_CALLS = new HashSet<>(Arrays.asList(
        "IFF", "NULLIF", "COALESCE", "NVL", "IFNULL", "ABS", "TO_NUMBER"));

    private final QueryExecutor executor;
    private final FrostlakeParser.SelectStatementContext statement;
    private final FrostlakeParser.SelectClauseContext clause;
    private final Table table;
    /** The FROM clause's relations, keyed by the name the query gives each, upper-cased. */
    private final Map<String, Table> relations;
    private final boolean outerJoined;
    /** The statement and the select of the derived relation the FROM holds, or null over catalog tables. */
    private final FrostlakeParser.SelectStatementContext bodyStatement;
    private final FrostlakeParser.SelectClauseContext body;
    /** The names the derived relation's own select gives its table, upper-cased; null over catalog tables. */
    private final Map<String, Table> bodyRelations;
    private Boolean pruned;
    private final Set<String> refusedKeys = new LinkedHashSet<>();
    /** Whether the query judged stands for a DELETE's or an UPDATE's WHERE (see {@link #forDml}). */
    private boolean judgingDml;
    /** Whether the select items alone are judged, the WHERE only pruning the rows (see {@link #forItems}). */
    private boolean itemsAlone;

    private CorrelationPlanJudgement(final QueryExecutor executor, final FrostlakeParser.SelectStatementContext statement,
                                     final FrostlakeParser.SelectClauseContext clause, final Table table,
                                     final Map<String, Table> relations, final boolean outerJoined,
                                     final FrostlakeParser.SelectStatementContext bodyStatement,
                                     final Map<String, Table> bodyRelations) {
        this.executor = executor;
        this.statement = statement;
        this.clause = clause;
        this.table = table;
        this.relations = relations;
        this.outerJoined = outerJoined;
        this.bodyStatement = bodyStatement;
        this.body = bodyStatement == null ? null : bodyStatement.selectOperand(0).selectClause();
        this.bodyRelations = bodyRelations;
    }

    /**
     * The judgement of a statement's select, or null where it does not apply: a query run for an outer row,
     * a relation body, a shape or a subquery being compiled, a FROM holding anything but catalog tables and
     * their joins, or no subquery to judge or to prune.
     *
     * @param relations the FROM clause's relations keyed by the name the query gives each, upper-cased
     */
    public static CorrelationPlanJudgement of(final QueryExecutor executor,
                                              final FrostlakeParser.SelectStatementContext statement,
                                              final FrostlakeParser.SelectClauseContext clause, final Table table,
                                              final Map<String, Table> relations,
                                              final Map<String, Object> lateralContext) {
        if (lateralContext != null || RelationBody.isActive() || RelationShapeOnly.isActive()
                || SubqueryCompilation.outerNames() != null || relations == null || relations.isEmpty()) {
            return null;
        }
        final FrostlakeParser.TableExpressionContext from = clause.tableExpression();
        if (from == null || !plainTables(from.tableReference())) {
            return null;
        }
        boolean outerJoined = false;
        for (final FrostlakeParser.JoinClauseContext join : from.joinClause()) {
            if (join.ASOF() != null || join.LATERAL() != null || join.asofMatchCondition() != null
                    || !plainTable(join.tableReference())) {
                return null;
            }
            outerJoined |= join.joinType() != null && (join.joinType().LEFT() != null
                || join.joinType().RIGHT() != null || join.joinType().FULL() != null);
        }
        if (from.tableReference().size() + from.joinClause().size() != new HashSet<>(relations.values()).size()) {
            return null;
        }
        for (final Table relation : relations.values()) {
            if (!relation.isCatalogResident()) {
                return null;
            }
        }
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        if (where != null && holds(where.booleanExpr(), FrostlakeParser.OuterJoinColumnExprContext.class)) {
            return null;   // an Oracle (+) marker makes the WHERE an outer join's condition
        }
        final CorrelationPlanJudgement judgement =
            new CorrelationPlanJudgement(executor, statement, clause, table, relations, outerJoined, null, null);
        return judgement.judgedClauses().isEmpty()
                && (where == null || judgement.subqueries(where.booleanExpr()).isEmpty())
                && judgement.antiJoins().isEmpty() && judgement.joinMemberships(false).isEmpty()
                && !QualifiedQuantifiedSubqueries.joinHoldsAny(clause)
            ? null : judgement;
    }

    /**
     * The judgement of a derived table's select over catalog tables, for its select items' anti-joins alone (see
     * {@link DerivedItemAntiJoins}).
     *
     * @param executor  the executor
     * @param statement the derived table's query
     * @param clause    the select of it judged
     * @param relations its tables by the names it gives them, upper-cased
     * @return the judgement
     */
    static CorrelationPlanJudgement ofTables(final QueryExecutor executor,
                                             final FrostlakeParser.SelectStatementContext statement,
                                             final FrostlakeParser.SelectClauseContext clause,
                                             final Map<String, Table> relations) {
        boolean outerJoined = false;
        for (final FrostlakeParser.JoinClauseContext join : clause.tableExpression().joinClause()) {
            outerJoined |= join.joinType() != null && (join.joinType().LEFT() != null
                || join.joinType().RIGHT() != null || join.joinType().FULL() != null);
        }
        return new CorrelationPlanJudgement(executor, statement, clause, relations.values().iterator().next(),
            relations, outerJoined, null, null);
    }

    /**
     * The refusal of the last anti-join of some of the select's items that live cannot evaluate, as
     * {@link #conditionalNotInRefusal} reports the statement's own; null where the planner prunes the scan or reads
     * one row.
     *
     * @param items the items judged
     * @return the refusal, placed, or null
     */
    RuntimeException antiJoinItemRefusal(final List<FrostlakeParser.SelectItemContext> items) {
        if (pruned() || readRowByRow()) {
            return null;
        }
        final List<ParserRuleContext> held = new ArrayList<>();
        for (final FrostlakeParser.SelectItemContext item : items) {
            collectUnsettled(item, held);
        }
        final NullableAntiJoins antiJoins = new NullableAntiJoins(executor,
            new CorrelatedSubqueryRule(executor, outerNames(), relations, null), relations).within(this);
        for (int i = held.size() - 1; i >= 0; i--) {
            if (antiJoins.refuses(held.get(i))) {
                return placedRefusal(NullableAntiJoins.anchor(lastOfItsCase(held.get(i))));
            }
        }
        return null;
    }

    /**
     * The judgement of a select over one derived relation that passes the columns of one catalog table through
     * (see the class comment), or null where the FROM is anything else or there is no subquery to judge.
     *
     * @param relations the FROM clause's one relation keyed by the names the query gives it, upper-cased
     * @param cteNames  the names of the common table expressions in scope, which a name in the derived
     *                  relation's own FROM would read ahead of a table
     */
    public static CorrelationPlanJudgement ofDerived(final QueryExecutor executor,
                                                     final FrostlakeParser.SelectStatementContext statement,
                                                     final FrostlakeParser.SelectClauseContext clause,
                                                     final Map<String, Table> relations,
                                                     final Map<String, Object> lateralContext,
                                                     final Set<String> cteNames) {
        if (lateralContext != null || RelationBody.isActive() || RelationShapeOnly.isActive()
                || SubqueryCompilation.outerNames() != null || relations == null
                || new HashSet<>(relations.values()).size() != 1) {
            return null;
        }
        final FrostlakeParser.TableExpressionContext from = clause.tableExpression();
        if (from == null || from.tableReference().size() != 1 || !from.joinClause().isEmpty()) {
            return null;
        }
        final FrostlakeParser.TableReferenceContext reference = from.tableReference(0);
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        if (source == null || reference.LATERAL() != null || reference.identifierList() != null
                || reference.pivotClause() != null || reference.unpivotClause() != null || reference.matchRecognizeClause() != null
                || reference.sampleClause() != null) {
            return null;
        }
        final Table derived = relations.values().iterator().next();
        if (derived == null || derived.isCatalogResident()) {
            return null;
        }
        // The body the relation runs: written in place, a common table expression of this statement, or a view's.
        final FrostlakeParser.SelectStatementContext written;
        boolean ownScope = false;
        if (source.selectStatement() != null) {
            written = source.selectStatement();
        } else if (source.tableQualifiedName() != null && source.timeTravelClause() == null) {
            final FrostlakeParser.SelectStatementContext common = commonBody(statement, source.tableQualifiedName());
            if (common != null) {
                written = common;
            } else {
                written = viewBody(executor, source.tableQualifiedName(), cteNames);
                ownScope = true;
            }
        } else {
            return null;
        }
        if (written == null || written.withClause() != null || written.selectOperand().size() != 1
                || written.selectOperand(0).selectClause() == null) {
            return null;
        }
        final FrostlakeParser.SelectClauseContext inner = written.selectOperand(0).selectClause();
        final FrostlakeParser.TableExpressionContext innerFrom = inner.tableExpression();
        if (inner.groupByClause() != null || inner.havingClause() != null || inner.qualifyClause() != null
                || inner.connectByClause() != null || inner.intoClause() != null || innerFrom == null
                || innerFrom.tableReference().size() != 1 || !innerFrom.joinClause().isEmpty()
                || !plainTable(innerFrom.tableReference(0))) {
            return null;
        }
        final Table stored = passedTable(executor, derived, innerFrom.tableReference(0), cteNames, ownScope);
        if (stored == null || !passesColumnsThrough(inner, stored)) {
            return null;
        }
        final Map<String, Table> outer = new LinkedHashMap<>();
        for (final String name : relations.keySet()) {
            outer.put(name, stored);
        }
        final Map<String, Table> within = new LinkedHashMap<>();
        within.put(stored.getName().toUpperCase(Locale.ROOT), stored);
        final FrostlakeParser.TableReferenceContext innerReference = innerFrom.tableReference(0);
        if (innerReference.aliasName() != null) {
            within.put(ParseTreeText.getIdentifier(innerReference.aliasName()).toUpperCase(Locale.ROOT), stored);
        } else if (innerReference.nonJoinKeywordIdentifier() != null) {
            within.put(SqlIdentifiers.canonicalText(innerReference.nonJoinKeywordIdentifier().getText()), stored);
        }
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        if (where != null && holds(where.booleanExpr(), FrostlakeParser.OuterJoinColumnExprContext.class)) {
            return null;
        }
        final CorrelationPlanJudgement judgement =
            new CorrelationPlanJudgement(executor, statement, clause, stored, outer, false, written, within);
        return judgement.judgedClauses().isEmpty() ? null : judgement;
    }

    /** The body of the common table expression of {@code statement} a FROM name reads, or null where it reads none. */
    private static FrostlakeParser.SelectStatementContext commonBody(final FrostlakeParser.SelectStatementContext statement,
                                                                    final FrostlakeParser.TableQualifiedNameContext name) {
        if (statement.withClause() == null || statement.withClause().RECURSIVE() != null) {
            return null;
        }
        final String read = SqlIdentifiers.canonicalText(name.getText());
        for (final FrostlakeParser.CteDefinitionContext common : statement.withClause().cteDefinition()) {
            if (common.columnListOptional() == null
                    && read.equals(SqlIdentifiers.canonicalText(common.nameStartPart().getText()))) {
                return common.selectStatement();
            }
        }
        return null;
    }

    /** The select a view runs, or null where the name reads no view — or a common table expression in scope. */
    private static FrostlakeParser.SelectStatementContext viewBody(final QueryExecutor executor,
                                                                  final FrostlakeParser.TableQualifiedNameContext name,
                                                                  final Set<String> cteNames) {
        final String read = SqlIdentifiers.canonicalText(name.getText());
        if (namesCommonExpression(read, cteNames)) {
            return null;
        }
        final View view;
        try {
            view = executor.getCatalog().resolveView(read);
        } catch (final RuntimeException notAView) {
            return null;
        }
        if (view == null || view.getDefinition() == null
                || view.getColumnNames() != null && !view.getColumnNames().isEmpty()) {
            return null;
        }
        return executor.subqueryStatement(view.getDefinition());
    }

    private static boolean namesCommonExpression(final String read, final Set<String> cteNames) {
        if (cteNames == null) {
            return false;
        }
        for (final String common : cteNames) {
            if (common != null && common.equalsIgnoreCase(read)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The catalog table a derived relation's select reads: the one the relation still carries the statistics of,
     * else — for a select written in the statement, whose names the session resolves — the table its FROM names.
     */
    private static Table passedTable(final QueryExecutor executor, final Table derived,
                                     final FrostlakeParser.TableReferenceContext reference, final Set<String> cteNames,
                                     final boolean ownScope) {
        final RelationStatistics kept = derived.getRelationStatistics();
        if (kept instanceof MergedRelationStatistics) {
            final Table source = ((MergedRelationStatistics) kept).sourceRelation();
            return source != null && source.isCatalogResident() ? source : null;
        }
        final String read = SqlIdentifiers.canonicalText(reference.tableSource().tableQualifiedName().getText());
        if (ownScope || namesCommonExpression(read, cteNames)) {
            return null;
        }
        final Table stored;
        try {
            stored = executor.getCatalog().resolveTable(read);
        } catch (final RuntimeException notATable) {
            return null;
        }
        return stored != null && stored.isCatalogResident() && stored.getQualifiedName() != null
            && executor.getStorageEngine().hasTable(stored.getQualifiedName()) && !StatementReadSet.liveRowsForbidden()
            ? stored : null;
    }

    /**
     * Whether a select passes its table's columns through under the table's own names: each item is the table's
     * star, one of its columns unrenamed, or a value of its own under a name that is none of the table's — so a
     * name of the table read from the relation is the table's column.
     */
    private static boolean passesColumnsThrough(final FrostlakeParser.SelectClauseContext inner, final Table stored) {
        for (final FrostlakeParser.SelectItemContext item : inner.selectList().selectItem()) {
            if (item instanceof FrostlakeParser.StarItemContext) {
                if (!((FrostlakeParser.StarItemContext) item).starModifier().isEmpty()) {
                    return false;
                }
                continue;
            }
            if (!(item instanceof FrostlakeParser.ExprItemContext)) {
                return false;
            }
            final FrostlakeParser.ExprItemContext named = (FrostlakeParser.ExprItemContext) item;
            final String alias = named.aliasName() != null ? ParseTreeText.getIdentifier(named.aliasName())
                : named.identifier() != null ? ParseTreeText.getIdentifier(named.identifier())
                : named.bareAliasWord() != null ? ParseTreeText.getIdentifier(named.bareAliasWord()) : null;
            if (alias != null) {
                if (stored.hasColumn(alias)) {
                    return false;
                }
                continue;
            }
            final FrostlakeParser.ExpressionContext value = named.booleanExpr() instanceof FrostlakeParser.ValueExprContext
                ? ((FrostlakeParser.ValueExprContext) named.booleanExpr()).expression() : null;
            if (value instanceof FrostlakeParser.QualifiedNameExprContext) {
                final String[] parts =
                    ParseTreeText.qualifiedNameParts(((FrostlakeParser.QualifiedNameExprContext) value).qualifiedName());
                if (!stored.hasColumn(parts[parts.length - 1])) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Whether the WHERE holds a subquery and the planner prunes the scan: no row reaches it, nor any subquery in it. */
    public boolean prunesWhere() {
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        return where != null && !subqueries(where.booleanExpr()).isEmpty() && pruned();
    }

    /**
     * Marks the query judged as the one a DELETE's or an UPDATE's WHERE is read into (see DmlCorrelationJudgement),
     * whose positive memberships are held to no rule a membership standing as a value is held to.
     *
     * @return this judgement
     */
    CorrelationPlanJudgement forDml() {
        judgingDml = true;
        return this;
    }

    /**
     * Marks the query judged as the one an UPDATE's SET value is read into as a select item, whose WHERE is judged on
     * its own.
     *
     * @return this judgement
     */
    CorrelationPlanJudgement forItems() {
        itemsAlone = true;
        return this;
    }

    /**
     * The refusal of the correlated subquery live cannot evaluate, or null. Of several it reports one, and which one
     * goes by why each is refused (live-verified):
     *
     * <ul>
     *   <li>a value subquery refused for its own aggregate over the outer row and its columns —
     *       {@code (SELECT MAX(fz.id + g.v) FROM g)} — outranks every other shape wherever it stands, and of several
     *       such the LAST is reported: the one written last in the select list, and with none there the last of the
     *       last clause that holds one ({@code SELECT ABS((SELECT …)), ABS((SELECT …))} is placed at the second,
     *       {@code WHERE … ORDER BY …} at the ORDER BY's);</li>
     *   <li>of the other shapes — a LIMIT, a query inside the subquery reading the outer row, an aggregate of the
     *       outer row alone — the FIRST is reported, in the order the plan reads them: the WHERE's, then the
     *       HAVING's and the QUALIFY's, then the ORDER BY's, and the select list's last — a QUALIFY's LIMIT subquery
     *       beside an ORDER BY's depth-two one is placed at the QUALIFY's, a select list's beside it at the ORDER
     *       BY's.</li>
     * </ul>
     *
     * <p>Every refused subquery is recorded in {@link #refusedKeys()}.
     */
    public RuntimeException refusal() {
        final RuntimeException bound = outerBoundRefusal();
        if (bound != null) {
            return bound;
        }
        final RuntimeException joined = outerJoinMembershipRefusal();
        if (joined != null) {
            return joined;
        }
        final boolean pruned = pruned();
        final boolean spared = pruned || readRowByRow();
        final Set<String> outerNames = outerNames();
        final RuntimeException conditioned = conditionedFeedRefusal(outerNames);
        if (conditioned != null) {
            return conditioned;
        }
        final RuntimeException nullTested = spared ? null : joinNullTestRefusal(outerNames);
        if (nullTested != null) {
            return nullTested;
        }
        final RuntimeException besideLateral = pruned ? null : joinLateralQueryRefusal(outerNames);
        if (besideLateral != null) {
            return besideLateral;
        }
        RuntimeException earlyInSelectList = null;
        RuntimeException earlyElsewhere = null;
        RuntimeException lateInWhere = null;
        Token lateInWhereUnplaced = null;
        RuntimeException lateInSelectList = null;
        RuntimeException lateInOrderBy = null;
        RuntimeException lateElsewhere = null;
        // The anti-join each refusal of one was raised for, which a later anti-join of a conditional may outrank.
        final Map<RuntimeException, ParserRuleContext> antiJoinOf = new IdentityHashMap<>();
        int subqueryCount = 0;
        for (final ParseTree judged : judgedClauses()) {
            final boolean selectItem = judged instanceof FrostlakeParser.SelectItemContext;
            final boolean where = !selectItem && !(judged instanceof FrostlakeParser.HavingClauseContext)
                && !(judged instanceof FrostlakeParser.QualifyClauseContext)
                && !(judged instanceof FrostlakeParser.OrderByClauseContext);
            for (final ParseTree subquery : subqueries(judged)) {
                final boolean kept = spared && (keptThroughTableFunction(subquery, outerNames)
                    || !pruned && (refusedOverAnyOuter(subquery, outerNames)
                        || refusedBesideLateralQuery(subquery, outerNames)));
                if (spared && !kept) {
                    continue;
                }
                subqueryCount++;
                final RuntimeException refused = judge(subquery, outerNames, kept);
                if (refused == null) {
                    continue;
                }
                if (NullableAntiJoins.isAntiJoin(subquery)) {
                    antiJoinOf.put(refused, (ParserRuleContext) subquery);
                }
                if (!judgedForItsAggregate && where && lateInWhere == null) {
                    lateInWhereUnplaced = unplacedAt;
                }
                if (judgedForItsAggregate) {
                    if (selectItem) {
                        earlyInSelectList = refused;
                    } else {
                        earlyElsewhere = refused;
                    }
                } else if (where) {
                    lateInWhere = lateInWhere == null ? refused : lateInWhere;
                } else if (selectItem) {
                    lateInSelectList = lateInSelectList == null ? refused : lateInSelectList;
                } else if (judged instanceof FrostlakeParser.OrderByClauseContext) {
                    lateInOrderBy = lateInOrderBy == null ? refused : lateInOrderBy;
                } else {
                    lateElsewhere = lateElsewhere == null ? refused : lateElsewhere;
                }
            }
        }
        if (earlyInSelectList != null) {
            return laterAntiJoinRefusal(earlyInSelectList, antiJoinOf, outerNames, spared);
        }
        if (earlyElsewhere != null) {
            return laterAntiJoinRefusal(earlyElsewhere, antiJoinOf, outerNames, spared);
        }
        if (lateInWhere != null && lateInWhereUnplaced != null && subqueryCount > 1) {
            // Beside another subquery of the statement, refused or not, a WHERE's depth-two one is placed
            // (live-verified).
            return placedRefusal(lateInWhereUnplaced);
        }
        final RuntimeException late = lateInWhere != null ? lateInWhere : lateElsewhere != null ? lateElsewhere
            : lateInOrderBy != null ? lateInOrderBy : lateInSelectList;
        if (late != null) {
            return laterAntiJoinRefusal(late, antiJoinOf, outerNames, spared);
        }
        if (spared) {
            return null;
        }
        final RuntimeException notIn = conditionalNotInRefusal(outerNames);
        return notIn != null ? notIn : qualifiedQuantifierRefusal(outerNames);
    }

    /**
     * A refusal raised for an anti-join, or the refusal of an anti-join inside a CASE or a conditional call that the
     * plan reads after it (see {@link #conditionalNotInRefusal}): of several refused anti-joins the last is reported,
     * so {@code SELECT k NOT IN (…), CASE WHEN k NOT IN (…) THEN 1 END} is placed at the CASE's, and a select list's
     * CASE beside a WHERE's {@code (k NOT IN (…)) IS NOT NULL} at the select list's (live-verified). Any other
     * refusal is kept.
     */
    private RuntimeException laterAntiJoinRefusal(final RuntimeException refused,
                                                  final Map<RuntimeException, ParserRuleContext> antiJoinOf,
                                                  final Set<String> outerNames, final boolean spared) {
        final ParserRuleContext raisedFor = antiJoinOf.get(refused);
        if (raisedFor == null || spared) {
            return refused;
        }
        final List<ParserRuleContext> ordered = antiJoins();
        final int raisedAt = ordered.indexOf(raisedFor);
        if (raisedAt < 0) {
            return refused;
        }
        final NullableAntiJoins antiJoins = new NullableAntiJoins(executor,
            new CorrelatedSubqueryRule(executor, outerNames, relations, null), relations).within(this);
        for (int i = ordered.size() - 1; i > raisedAt; i--) {
            final ParserRuleContext later = ordered.get(i);
            if (antiJoins.refuses(later)) {
                final FrostlakeParser.SelectStatementContext subquery = NullableAntiJoins.queryOf(later);
                refusedKeys.add(PlannedCorrelations.membershipKey(ParseTreeText.getOriginalText(subquery)));
                return placedRefusal(NullableAntiJoins.anchor(lastOfItsCase(later)));
            }
        }
        final ParserRuleContext reported = lastOfItsCase(raisedFor);
        return reported == raisedFor ? refused : placedRefusal(NullableAntiJoins.anchor(reported));
    }

    /**
     * The refusal of a membership or quantified comparison over a query filtered by a QUALIFY that live cannot
     * evaluate (see {@link QualifiedQuantifiedSubqueries}), or null.
     */
    private RuntimeException qualifiedQuantifierRefusal(final Set<String> outerNames) {
        final ParserRuleContext refused = new QualifiedQuantifiedSubqueries(
            new CorrelatedSubqueryRule(executor, outerNames, relations, null)).refused(clause, statement);
        if (refused == null) {
            return null;
        }
        refusedKeys.add(PlannedCorrelations.membershipKey(
            ParseTreeText.getOriginalText(NullableAntiJoins.queryOf(refused))));
        return placedRefusal(NullableAntiJoins.anchor(refused));
    }

    /**
     * Whether the statistics of the statement's relations prove one side of an OR false of every row: an anti-join
     * beside it stands as the filter it would be alone (see {@link NullableAntiJoins}).
     */
    boolean provesFalse(final FrostlakeParser.BooleanExprContext side) {
        return provenFalse(side, clause, relations);
    }

    /**
     * The refusal of an anti-join live cannot evaluate (see {@link NullableAntiJoins}) where it stands inside a CASE
     * or a conditional call, whose operands are judged no further, or anywhere else the judgement of the clause's
     * subqueries passed it by: {@code CASE WHEN id NOT IN (SELECT gn.id FROM gn) THEN 1 END} in a select list is
     * refused as the bare NOT IN is. Of several the LAST is reported, in the order the plan reads them (see
     * {@link #antiJoins}): {@code CASE WHEN k NOT IN (…) THEN 1 WHEN NOT (k NOT IN (…)) THEN 0 END} is placed at the
     * second, and one in the select list outranks one in the WHERE (all live-verified). Null for none.
     */
    private RuntimeException conditionalNotInRefusal(final Set<String> outerNames) {
        final NullableAntiJoins antiJoins = new NullableAntiJoins(executor,
            new CorrelatedSubqueryRule(executor, outerNames, relations, null), relations).within(this);
        ParserRuleContext last = null;
        for (final ParserRuleContext antiJoin : antiJoins()) {
            if (antiJoins.refuses(antiJoin)) {
                last = antiJoin;
            }
        }
        if (last == null) {
            return null;
        }
        final FrostlakeParser.SelectStatementContext subquery = NullableAntiJoins.queryOf(last);
        refusedKeys.add(PlannedCorrelations.membershipKey(ParseTreeText.getOriginalText(subquery)));
        return placedRefusal(NullableAntiJoins.anchor(lastOfItsCase(last)));
    }

    /**
     * Where the refusal of an anti-join standing in a CASE is placed: at the last anti-join the CASE holds, refused
     * alone or not. {@code CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 WHEN k NOT IN (SELECT k FROM w3
     * WHERE p.id > 1) THEN 0 ELSE 9 END} is placed at the second NOT IN, which alone is answered (live-verified).
     * Any other anti-join is placed where it stands.
     */
    private static ParserRuleContext lastOfItsCase(final ParserRuleContext antiJoin) {
        for (ParseTree at = antiJoin.getParent(); at != null; at = at.getParent()) {
            if (at instanceof FrostlakeParser.SelectStatementContext) {
                return antiJoin;
            }
            if (at instanceof FrostlakeParser.CaseExprContext) {
                final List<ParserRuleContext> held = new ArrayList<>();
                NullableAntiJoins.collect(at, held);
                return held.isEmpty() ? antiJoin : held.get(held.size() - 1);
            }
        }
        return antiJoin;
    }

    /**
     * The anti-joins over a query (see {@link NullableAntiJoins}) that the WHERE, the HAVING, the ORDER BY and the
     * select list hold outside any nested select, in the order the plan reads those clauses: a WHERE's before an
     * ORDER BY's, either before a select list's (live-verified).
     */
    private List<ParserRuleContext> antiJoins() {
        final List<ParseTree> parts = new ArrayList<>();
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        if (where != null) {
            parts.add(where);
        }
        if (clause.havingClause() != null) {
            parts.add(clause.havingClause());
        }
        if (statement.orderByClause() != null && statement.selectOperand().size() == 1 && !answersOneRow()) {
            parts.add(statement.orderByClause());
        }
        for (final FrostlakeParser.SelectItemContext item : clause.selectList().selectItem()) {
            parts.add(item);
        }
        final List<ParserRuleContext> found = new ArrayList<>();
        for (final ParseTree part : parts) {
            collectUnsettled(part, found);
        }
        return found;
    }

    /**
     * The anti-joins a node holds outside any nested select, but for those in a CASE or a conditional call whose every
     * result a constant or the statistics settle to one value: the conditional folds to that value before its
     * conditions are judged. {@code IFF(k NOT IN (SELECT k FROM w3), 1, 1)} is answered wherever it stands, and so
     * are {@code IFF(…, TRUE, 1 = 1)}, {@code IFF(…, 1, 1.0)}, {@code IFF(…, NULL, NULL)}, {@code IFF(…, id > 0, id
     * > 0)} over positive ids, {@code NVL2(…, 1, 1)}, {@code CASE WHEN … THEN 1 ELSE 1 END} and a simple CASE alike,
     * where {@code IFF(…, id, id)}, {@code IFF(…, 'a', 'A')} and a CASE with no ELSE are refused (live-verified).
     */
    private void collectUnsettled(final ParseTree node, final List<ParserRuleContext> into) {
        if (node == null || node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (NullableAntiJoins.isAntiJoin(node)) {
            into.add((ParserRuleContext) node);
        }
        if (isConditional(node) && (settlesToOneValue(node) || testedOverNoNull(node))) {
            // One reading the outer row is judged still: IFF(k NOT IN (SELECT k FROM w3 WHERE p.id > 0), 1, 1) is
            // refused (live-verified).
            // A simple CASE folds whole: CASE k NOT IN (SELECT k FROM w3 WHERE p.id > 0) WHEN TRUE THEN 1 ELSE 1 END is
            // answered (live-verified).
            if (isSimpleCase(node)) {
                return;
            }
            final List<ParserRuleContext> held = new ArrayList<>();
            NullableAntiJoins.collect(node, held);
            final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, outerNames());
            for (final ParserRuleContext antiJoin : held) {
                if (antiJoin != node && rule.readsOuterName(NullableAntiJoins.queryOf(antiJoin))) {
                    into.add(antiJoin);
                }
            }
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectUnsettled(node.getChild(i), into);
        }
    }

    /**
     * Whether a node is an IFF tested for NULL whose two results are each a call that never answers NULL, which settles
     * the test before the IFF's condition is planned: {@code IFF(k NOT IN (SELECT k FROM w3), RANDOM(), RANDOM()) IS
     * NOT NULL} is answered (live-verified).
     */
    private static boolean testedOverNoNull(final ParseTree node) {
        if (!(node instanceof FrostlakeParser.FunctionCallExprContext)
                || !(node.getParent() instanceof FrostlakeParser.IsNullExprContext)) {
            return false;
        }
        final FrostlakeParser.FunctionCallExprContext call = (FrostlakeParser.FunctionCallExprContext) node;
        if (!"IFF".equalsIgnoreCase(call.functionName().getText()) || call.functionArgList() == null
                || call.functionArgList().functionArg().size() != 3) {
            return false;
        }
        final ResultNullability judge = new ResultNullability(null, null);
        for (int i = 1; i < 3; i++) {
            final Expression result;
            try {
                result = ExpressionEvaluator.parse(
                    ParseTreeText.getOriginalText(call.functionArgList().functionArg(i)));
            } catch (final RuntimeException unparsed) {
                return false;
            }
            if (!(result instanceof FunctionCallExpression) || judge.of(result)) {
                return false;
            }
        }
        return true;
    }

    /** Whether a node is a CASE testing one subject against its WHEN values. */
    private static boolean isSimpleCase(final ParseTree node) {
        return node instanceof FrostlakeParser.CaseExprContext
            && ((FrostlakeParser.CaseExprContext) node).caseExpression() instanceof FrostlakeParser.SimpleCaseExprContext;
    }

    /** Whether every result a conditional may give is one constant (see {@link #collectUnsettled}). */
    private boolean settlesToOneValue(final ParseTree conditional) {
        final List<ParserRuleContext> results = new ArrayList<>();
        boolean implicitNull = false;
        if (conditional instanceof FrostlakeParser.CaseExprContext) {
            final FrostlakeParser.CaseExpressionContext written =
                ((FrostlakeParser.CaseExprContext) conditional).caseExpression();
            if (written instanceof FrostlakeParser.SearchedCaseExprContext) {
                final FrostlakeParser.SearchedCaseExprContext searched =
                    (FrostlakeParser.SearchedCaseExprContext) written;
                boolean taken = false;
                for (final FrostlakeParser.WhenClauseContext when : searched.whenClause()) {
                    final Object condition = decided(when.booleanExpr(0));
                    if (Boolean.FALSE.equals(condition) || condition == null) {
                        continue;
                    }
                    results.add(when.booleanExpr(1));
                    if (Boolean.TRUE.equals(condition)) {
                        taken = true;
                        break;
                    }
                }
                if (!taken) {
                    if (searched.booleanExpr() != null) {
                        results.add(searched.booleanExpr());
                    } else {
                        implicitNull = true;
                    }
                }
            } else if (written instanceof FrostlakeParser.SimpleCaseExprContext) {
                final FrostlakeParser.SimpleCaseExprContext simple = (FrostlakeParser.SimpleCaseExprContext) written;
                for (final FrostlakeParser.WhenClauseContext when : simple.whenClause()) {
                    results.add(when.booleanExpr(1));
                }
                if (simple.booleanExpr() != null) {
                    results.add(simple.booleanExpr());
                } else {
                    implicitNull = true;
                }
            } else {
                return false;
            }
        } else {
            final FrostlakeParser.FunctionCallExprContext call = (FrostlakeParser.FunctionCallExprContext) conditional;
            final String name = call.functionName().getText().toUpperCase(Locale.ROOT);
            if (!("IFF".equals(name) || "NVL2".equals(name)) || call.functionArgList() == null
                    || call.functionArgList().functionArg().size() != 3) {
                return false;
            }
            results.add(call.functionArgList().functionArg(1));
            results.add(call.functionArgList().functionArg(2));
        }
        if (results.isEmpty()) {
            return false;
        }
        Object first = null;
        boolean seen = implicitNull;
        for (final ParserRuleContext result : results) {
            final Object value = decided(result);
            if (value == NOT_CONSTANT) {
                return false;
            }
            if (!seen) {
                first = value;
                seen = true;
            } else if (!sameConstant(first, value)) {
                return false;
            }
        }
        return true;
    }

    /** Whether two folded constants are one value: both NULL, or of one kind and equal. */
    private static boolean sameConstant(final Object one, final Object other) {
        if (one == null || other == null) {
            return one == null && other == null;
        }
        final boolean sameKind = one instanceof Number && other instanceof Number
            || one instanceof Boolean && other instanceof Boolean
            || one instanceof String && other instanceof String;
        return sameKind && ValueComparisons.compareValues(one, other) == 0;
    }

    /**
     * The memberships standing as conjuncts of a join's ON, through AND and parentheses, each with its join, in the
     * order written: IN, quantified comparisons and EXISTS.
     *
     * @param outerOnly true for those of outer joins alone
     */
    private List<ParseTree[]> joinMemberships(final boolean outerOnly) {
        final List<ParseTree[]> found = new ArrayList<>();
        final FrostlakeParser.TableExpressionContext from = clause.tableExpression();
        if (from == null) {
            return found;
        }
        for (final FrostlakeParser.JoinClauseContext join : from.joinClause()) {
            if (join.booleanExpr() == null || outerOnly && (join.joinType() == null || join.joinType().LEFT() == null
                    && join.joinType().RIGHT() == null && join.joinType().FULL() == null)) {
                continue;
            }
            final List<FrostlakeParser.BooleanExprContext> conjuncts = new ArrayList<>();
            collectConjuncts(join.booleanExpr(), conjuncts);
            for (final FrostlakeParser.BooleanExprContext conjunct : conjuncts) {
                final ParseTree membership = conjunct instanceof FrostlakeParser.ValueExprContext
                    ? ((FrostlakeParser.ValueExprContext) conjunct).expression() : null;
                if (membership instanceof FrostlakeParser.InSubqueryExprContext
                        || membership instanceof FrostlakeParser.ExistsExprContext
                        || membership instanceof FrostlakeParser.QuantifiedComparisonExprContext
                            && ((FrostlakeParser.QuantifiedComparisonExprContext) membership).selectStatement() != null) {
                    found.add(new ParseTree[] {join, membership});
                }
            }
        }
        return found;
    }

    /**
     * The refusal of the first positive membership in a join's ON whose query tests the outer row for NULL, or null: it
     * stands as a value there, as in a select list. {@code o JOIN nn ON nn.k = 1 AND EXISTS (SELECT 1 FROM i WHERE o.k
     * IS NULL)}, the same IN and the LEFT JOIN are refused, where {@code … WHERE o.k IS NULL OR i.k = 1} and a test the
     * statistics settle are answered (live-verified).
     */
    private RuntimeException joinNullTestRefusal(final Set<String> outerNames) {
        for (final ParseTree[] found : joinMemberships(false)) {
            final ParserRuleContext node = (ParserRuleContext) found[1];
            final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, outerNames, relations,
                outerJoined ? null : new CatalogRelationConstancy(executor, relations));
            final Token at = nullTestAnchor(rule, node);
            if (at != null) {
                refusedKeys.add(PlannedCorrelations.membershipKey(ParseTreeText.getOriginalText(selectOf(node))));
                return placedRefusal(at);
            }
        }
        return null;
    }

    /**
     * The refusal of the first IN of a join's ON whose query joins a lateral query, at that query, or null: {@code t x
     * JOIN u z ON z.k = x.n AND x.n IN (SELECT l.v FROM u y, LATERAL (SELECT y.k v) l)} is refused as the same IN of a
     * select list is, and {@code 1 IN (…)}, which reads no row, at no place (live-verified).
     */
    private RuntimeException joinLateralQueryRefusal(final Set<String> outerNames) {
        for (final ParseTree[] found : joinMemberships(false)) {
            final ParseTree node = found[1];
            if (node instanceof FrostlakeParser.InSubqueryExprContext && refusedBesideLateralQuery(node, outerNames)) {
                refusedKeys.add(PlannedCorrelations.membershipKey(ParseTreeText.getOriginalText(selectOf(node))));
                return isConstantText(((FrostlakeParser.InSubqueryExprContext) node).expression())
                    ? new UnsupportedSubqueryException(
                        SqlCompilationError.of("Unsupported subquery type cannot be evaluated"))
                    : placedRefusal(selectOf(node).getStart());
            }
        }
        return null;
    }

    /**
     * Where a positive membership is refused for the NULL test its query makes of the outer row: an EXISTS at its
     * EXISTS, an IN at its query, an ANY at its quantifier; null for one that is not, and for any other node.
     */
    static Token nullTestAnchor(final CorrelatedSubqueryRule rule, final ParseTree node) {
        if (node instanceof FrostlakeParser.ExistsExprContext) {
            final FrostlakeParser.ExistsExprContext exists = (FrostlakeParser.ExistsExprContext) node;
            return rule.refusedForNullTest(exists.selectStatement(), false) ? exists.EXISTS().getSymbol() : null;
        }
        if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            final FrostlakeParser.InSubqueryExprContext in = (FrostlakeParser.InSubqueryExprContext) node;
            return in.NOT() == null && rule.refusedForNullTest(in.selectStatement(), true)
                ? in.selectStatement().getStart() : null;
        }
        if (node instanceof FrostlakeParser.QuantifiedComparisonExprContext) {
            final FrostlakeParser.QuantifiedComparisonExprContext any =
                (FrostlakeParser.QuantifiedComparisonExprContext) node;
            return any.selectStatement() != null && any.quantifier().ALL() == null
                && rule.refusedForNullTest(any.selectStatement(), true) ? any.quantifier().getStart() : null;
        }
        return null;
    }

    /**
     * The refusal of the first membership in the ON of an outer join that no join answers, or null. Of a LEFT or a
     * RIGHT join, a positive IN or an ANY / SOME comparison is refused where it reads both the joined relation and
     * one before it, through its subject and its query together: {@code o LEFT JOIN i ON i.k = o.k AND i.val IN
     * (SELECT val FROM i i2 WHERE i2.k = o.k)}, the same over a constant filter {@code o.k = 2} of the query, with
     * {@code o.id + val} for its item or with {@code i.val + o.id} for an uncorrelated query's subject are refused,
     * as are the RIGHT join so written either way round and {@code i.val > ANY (…)}; one reading the joined relation
     * alone, the same IN uncorrelated, an EXISTS and a scalar subquery are answered. Of a FULL join every correlated
     * membership is refused, an EXISTS too, a scalar subquery answered. A membership the statistics fold away first —
     * a query proven empty, a subject never equal to its item — is not judged; NOT IN and {@code ALL} are left to
     * the rest of the judgement (live-verified).
     */
    private RuntimeException outerJoinMembershipRefusal() {
        if (readRowByRow()) {
            return null;
        }
        final Set<String> outerNames = outerNames();
        final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, outerNames, relations, null);
        for (final ParseTree[] found : joinMemberships(true)) {
            final FrostlakeParser.JoinClauseContext join = (FrostlakeParser.JoinClauseContext) found[0];
            final ParseTree node = found[1];
            final FrostlakeParser.SelectStatementContext query = selectOf(node);
            final FrostlakeParser.ExpressionContext subject;
            final Token at;
            if (node instanceof FrostlakeParser.InSubqueryExprContext) {
                final FrostlakeParser.InSubqueryExprContext in = (FrostlakeParser.InSubqueryExprContext) node;
                if (in.NOT() != null) {
                    continue;
                }
                subject = in.expression();
                at = query.getStart();
            } else if (node instanceof FrostlakeParser.QuantifiedComparisonExprContext) {
                final FrostlakeParser.QuantifiedComparisonExprContext quantified =
                    (FrostlakeParser.QuantifiedComparisonExprContext) node;
                if (quantified.quantifier().ALL() != null) {
                    continue;
                }
                subject = quantified.expression(0);
                at = quantified.quantifier().getStart();
            } else {
                subject = null;
                at = ((FrostlakeParser.ExistsExprContext) node).EXISTS().getSymbol();
            }
            final boolean full = join.joinType().FULL() != null;
            if (subject == null && !full) {
                continue;
            }
            final Set<Table> read = new HashSet<>();
            if (subject != null && !tablesRead(subject, read, relations)) {
                continue;
            }
            boolean placed = true;
            for (final FrostlakeParser.QualifiedNameExprContext reference : rule.enclosingReferences(query)) {
                final Table owner = ownerOf(reference.qualifiedName(), relations);
                if (owner == null) {
                    placed = false;
                    break;
                }
                read.add(owner);
            }
            final Table joined = joinedTable(join);
            if (!placed || joined == null) {
                continue;
            }
            final boolean bothSides = read.contains(joined) && read.size() > 1;
            final boolean correlated = !rule.readsNoOuterName(query);
            if (!(bothSides || full && correlated) || rule.provesNoRow(query)
                    || subject != null && rule.subjectRuledOut(query, ParseTreeText.getOriginalText(subject))) {
                continue;
            }
            refusedKeys.add(PlannedCorrelations.membershipKey(ParseTreeText.getOriginalText(query)));
            return placedRefusal(at);
        }
        return null;
    }

    /** The catalog table a join adds to the FROM, or null where it is not one of the statement's relations. */
    private Table joinedTable(final FrostlakeParser.JoinClauseContext join) {
        final FrostlakeParser.TableReferenceContext reference = join.tableReference();
        final String name;
        if (reference.aliasName() != null) {
            name = ParseTreeText.getIdentifier(reference.aliasName());
        } else if (reference.nonJoinKeywordIdentifier() != null) {
            name = SqlIdentifiers.canonicalText(reference.nonJoinKeywordIdentifier().getText());
        } else if (reference.tableSource() != null && reference.tableSource().tableQualifiedName() != null) {
            final String[] parts = ParseTreeText.qualifiedNameParts(reference.tableSource().tableQualifiedName());
            name = parts[parts.length - 1];
        } else {
            name = null;
        }
        return name == null ? null : relations.get(name.toUpperCase(Locale.ROOT));
    }

    /**
     * Whether a subquery reads the outer row through a table function over a scan the planner prunes, or over
     * a relation that does not hold exactly one row: neither pruning nor a row-by-row read spares it.
     */
    private boolean keptThroughTableFunction(final ParseTree node, final Set<String> outerNames) {
        final List<FrostlakeParser.QualifiedNameExprContext> reads =
            new CorrelatedSubqueryRule(executor, outerNames, relations).tableFunctionOuterReads(selectOf(node));
        if (reads.isEmpty()) {
            return false;
        }
        // A NOT IN and an ALL so fed are computed for every outer row, one row or many: their own rules judge them.
        if (universal(node)) {
            return true;
        }
        // Over a derived relation only what prunes the relation itself counts: the statement's own WHERE and
        // LIMIT fold the subquery away with it.
        if (body == null ? pruned() : bodyPruned()) {
            return true;
        }
        for (final FrostlakeParser.QualifiedNameExprContext read : reads) {
            final Table owner = ownerOf(read.qualifiedName(), relations);
            if (owner == null || executor.storedRowCount(owner) != 1
                    || !boundedByStatistics(owner, read.qualifiedName())) {
                return true;
            }
        }
        return false;
    }

    /** The calls that answer a value for every row: a count and a place among the rows. */
    private static final Set<String> NEVER_NULL_CALLS = new HashSet<>(Arrays.asList(
        "COUNT", "COUNT_IF", "ROW_NUMBER", "RANK", "DENSE_RANK", "NTILE", "PERCENT_RANK", "CUME_DIST"));

    /** The calls that answer their last argument where the ones before it are NULL. */
    private static final Set<String> NULL_REPLACING_CALLS = new HashSet<>(Arrays.asList("COALESCE", "NVL", "IFNULL"));

    /**
     * Whether the statistics of the statement's relations tell a NOT IN's or an ALL's subject is NULL on no row:
     * a column holding no NULL, {@code COALESCE(n, 0)}, a constant. Over such a subject a fed query whose item
     * is never NULL either is refused, where a subject or an item that may be NULL is computed for every row:
     * over an {@code n} holding no NULL, {@code n NOT IN (SELECT ROW_NUMBER() OVER (ORDER BY f.index) FROM
     * TABLE(FLATTEN(o.arr)) f)} and {@code (SELECT COUNT(*) …)} are refused and {@code (SELECT MAX(f.value)
     * OVER () …)} is answered; over an {@code n} holding a NULL all three are answered (live-verified).
     */
    private boolean neverNull(final FrostlakeParser.ExpressionContext subject) {
        if (relations == null || relations.isEmpty()) {
            return false;
        }
        try {
            final ValueRange range =
                new CorrelatedFilterFold(executor, relations).rangeOf(ParseTreeText.getOriginalText(subject));
            return range != null && !range.isNullable();
        } catch (final RuntimeException unread) {
            return false;
        }
    }

    /**
     * Whether a query's one item is never NULL by what it is: a count or a rank, a value replacing NULL by one,
     * a sum, difference or product of such, or a derived table's item of that kind. A literal is one value and
     * is compared as that value, so it is not such an item.
     */
    private boolean itemNeverNull(final FrostlakeParser.SelectStatementContext query, final int depth) {
        final FrostlakeParser.SelectClauseContext clause = CorrelatedSubqueryRule.mainClause(query);
        if (clause == null || clause.selectList().selectItem().size() != 1) {
            return false;
        }
        final FrostlakeParser.ExpressionContext value =
            SelectItemAccessors.getItemValueExpr(clause.selectList().selectItem(0));
        if (value == null) {
            return false;
        }
        final Expression item;
        try {
            item = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(value));
        } catch (final RuntimeException unparsed) {
            return false;
        }
        return !(item instanceof LiteralExpression) && neverNull(item, clause, depth);
    }

    private boolean neverNull(final Expression item, final FrostlakeParser.SelectClauseContext clause,
                              final int depth) {
        if (item instanceof LiteralExpression) {
            return ((LiteralExpression) item).getValue() != null;
        }
        if (item instanceof WindowFunctionExpression) {
            final String name = ((WindowFunctionExpression) item).getFunctionName();
            return name != null && NEVER_NULL_CALLS.contains(name.toUpperCase(Locale.ROOT));
        }
        if (item instanceof FunctionCallExpression) {
            final FunctionCallExpression call = (FunctionCallExpression) item;
            final String name = call.getFunctionName() == null ? "" : call.getFunctionName().toUpperCase(Locale.ROOT);
            if (NEVER_NULL_CALLS.contains(name)) {
                return true;
            }
            if (NULL_REPLACING_CALLS.contains(name)) {
                for (final Expression argument : call.getArguments()) {
                    if (neverNull(argument, clause, depth)) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (item instanceof BinaryOperationExpression) {
            final BinaryOperationExpression operation = (BinaryOperationExpression) item;
            final BinaryOperator operator = operation.getOperator();
            return (operator == BinaryOperator.ADD || operator == BinaryOperator.SUBTRACT
                    || operator == BinaryOperator.MULTIPLY)
                && neverNull(operation.getLeft(), clause, depth) && neverNull(operation.getRight(), clause, depth);
        }
        if (item instanceof ColumnReferenceExpression && depth < 3 && clause.tableExpression() != null) {
            return derivedItemNeverNull(((ColumnReferenceExpression) item).getColumnName(), clause, depth);
        }
        return false;
    }

    /** Whether a name is the alias of a derived table's item that is never NULL (see {@link #itemNeverNull}). */
    private boolean derivedItemNeverNull(final String name, final FrostlakeParser.SelectClauseContext clause,
                                         final int depth) {
        final List<FrostlakeParser.TableReferenceContext> references = new ArrayList<>();
        collectDerivedTables(clause.tableExpression(), references);
        for (final FrostlakeParser.TableReferenceContext reference : references) {
            final FrostlakeParser.SelectClauseContext body =
                CorrelatedSubqueryRule.mainClause(reference.tableSource().selectStatement());
            if (body == null) {
                continue;
            }
            for (final FrostlakeParser.SelectItemContext candidate : body.selectList().selectItem()) {
                if (!(candidate instanceof FrostlakeParser.ExprItemContext)) {
                    continue;
                }
                final FrostlakeParser.ExprItemContext named = (FrostlakeParser.ExprItemContext) candidate;
                final String alias = named.aliasName() != null ? ParseTreeText.getIdentifier(named.aliasName())
                    : named.identifier() != null ? ParseTreeText.getIdentifier(named.identifier()) : null;
                final FrostlakeParser.ExpressionContext value = SelectItemAccessors.getItemValueExpr(candidate);
                if (alias == null || value == null || !alias.equalsIgnoreCase(name)) {
                    continue;
                }
                try {
                    return neverNull(ExpressionEvaluator.parse(ParseTreeText.getOriginalText(value)), body, depth + 1);
                } catch (final RuntimeException unparsed) {
                    return false;
                }
            }
        }
        return false;
    }

    /** The derived tables of a FROM, but not those of a query nested in it. */
    private static void collectDerivedTables(final ParseTree node,
                                             final List<FrostlakeParser.TableReferenceContext> into) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        if (node instanceof FrostlakeParser.TableReferenceContext
                && ((FrostlakeParser.TableReferenceContext) node).tableSource() != null
                && ((FrostlakeParser.TableReferenceContext) node).tableSource().selectStatement() != null) {
            into.add((FrostlakeParser.TableReferenceContext) node);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectDerivedTables(node.getChild(i), into);
        }
    }

    /**
     * The refusal of a subquery whose table function reads the outer row as the right side of a join written
     * with an ON (see {@link CorrelatedSubqueryRule#fedThroughConditionedJoin}); null for none. The join is
     * refused while the statement compiles: over an outer relation of no row, and in a WHERE the plan prunes.
     */
    private RuntimeException conditionedFeedRefusal(final Set<String> outerNames) {
        final List<ParseTree> clauses = new ArrayList<>();
        clauses.addAll(clause.selectList().selectItem());
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        for (final ParseTree held : new ParseTree[] {where, clause.havingClause(), clause.qualifyClause(),
            statement.orderByClause()}) {
            if (held != null) {
                clauses.add(held);
            }
        }
        final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, outerNames, relations);
        for (final ParseTree held : clauses) {
            for (final ParseTree subquery : subqueries(held)) {
                if (rule.fedThroughConditionedJoin(selectOf(subquery))) {
                    return new RuntimeException("Unsupported feature 'lateral table function called with "
                        + "OUTER JOIN syntax or a join predicate (ON clause)'.");
                }
            }
        }
        return null;
    }

    /** Whether a subquery stands under NOT IN or ALL, which every row of its query must pass. */
    private static boolean universal(final ParseTree node) {
        if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            return ((FrostlakeParser.InSubqueryExprContext) node).NOT() != null;
        }
        if (node instanceof FrostlakeParser.TupleInSubqueryExprContext) {
            return ((FrostlakeParser.TupleInSubqueryExprContext) node).NOT() != null;
        }
        return node instanceof FrostlakeParser.QuantifiedComparisonExprContext
            && ((FrostlakeParser.QuantifiedComparisonExprContext) node).quantifier().ALL() != null;
    }

    /**
     * Whether the statistics of a one-row table hold a column's one value, which the plan then reads as a
     * constant: they keep the least and the greatest of a number, a text or a date, and nothing of an ARRAY, an
     * OBJECT or a VARIANT, so {@code FLATTEN(E.arr)} is refused over one row where
     * {@code FLATTEN(ARRAY_CONSTRUCT(E.a))} is answered (live-verified).
     */
    private static boolean boundedByStatistics(final Table owner, final FrostlakeParser.QualifiedNameContext name) {
        final String[] parts = ParseTreeText.qualifiedNameParts(name);
        final String column = parts[parts.length - 1];
        for (final TableColumn candidate : owner.getColumns()) {
            if (candidate.getName().equalsIgnoreCase(column)) {
                final DataType type = candidate.getDataType();
                return !(type instanceof ArrayType || type instanceof ObjectType || type instanceof VariantType
                    || type instanceof MapType);
            }
        }
        return false;
    }

    /**
     * The refusal of the first subquery holding a GENERATOR whose bound reads the outer row (see
     * {@link GeneratorBounds#outerBoundRefusal}), judged as the call is bound, before any subquery is planned; null
     * for none.
     */
    private RuntimeException outerBoundRefusal() {
        for (final ParseTree judged : judgedClauses()) {
            for (final ParseTree subquery : subqueries(judged)) {
                final FrostlakeParser.SelectStatementContext query = selectOf(subquery);
                final RuntimeException refused = GeneratorBounds.outerBoundRefusal(executor, query, relations);
                if (refused != null) {
                    final String text = ParseTreeText.getOriginalText(query);
                    final boolean scalar = subquery instanceof FrostlakeParser.ScalarSubqueryExprContext
                        || subquery instanceof FrostlakeParser.FunctionArgContext;
                    refusedKeys.add(scalar ? PlannedCorrelations.valueKey(text)
                        : PlannedCorrelations.membershipKey(text));
                    return refused;
                }
            }
        }
        return null;
    }

    /**
     * Whether a membership is refused over a relation read row by row as over any other (see
     * {@link CorrelatedSubqueryRule#refusesMembershipOverAnyOuter}).
     */
    private boolean refusedOverAnyOuter(final ParseTree node, final Set<String> outerNames) {
        return node instanceof FrostlakeParser.InSubqueryExprContext
            && new CorrelatedSubqueryRule(executor, outerNames, relations, null).refusesMembershipOverAnyOuter(
                ((FrostlakeParser.InSubqueryExprContext) node).selectStatement());
    }

    /**
     * Whether a subquery is refused for the lateral query its FROM joins over relations read row by row too (see
     * {@link CorrelatedSubqueryRule#refusesBesideLateralQuery}).
     */
    private boolean refusedBesideLateralQuery(final ParseTree node, final Set<String> outerNames) {
        return new CorrelatedSubqueryRule(executor, outerNames, relations, null)
            .refusesBesideLateralQuery((ParserRuleContext) node, selectOf(node), true);
    }

    /** The select a judged subquery node runs. */
    private static FrostlakeParser.SelectStatementContext selectOf(final ParseTree node) {
        if (node instanceof FrostlakeParser.ScalarSubqueryExprContext) {
            return ((FrostlakeParser.ScalarSubqueryExprContext) node).selectStatement();
        }
        if (node instanceof FrostlakeParser.FunctionArgContext) {
            return ((FrostlakeParser.FunctionArgContext) node).selectStatement();
        }
        if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            return ((FrostlakeParser.InSubqueryExprContext) node).selectStatement();
        }
        if (node instanceof FrostlakeParser.TupleInSubqueryExprContext) {
            return ((FrostlakeParser.TupleInSubqueryExprContext) node).selectStatement();
        }
        if (node instanceof FrostlakeParser.QuantifiedComparisonExprContext) {
            return ((FrostlakeParser.QuantifiedComparisonExprContext) node).selectStatement();
        }
        return ((FrostlakeParser.ExistsExprContext) node).selectStatement();
    }

    /** Whether the subquery {@link #judge} refused last is of the shape the account refuses in its earlier pass. */
    private boolean judgedForItsAggregate;

    /** Where the subquery the last judgement refused with no place stands, or null when it gave one. */
    private Token unplacedAt;

    /** The subqueries under an unsettled conditional, judged for a lateral query's join alone. */
    private final Set<ParseTree> judgedForLateralOnly = new HashSet<>();

    /** The subqueries {@link #refusal()} refused, keyed as {@link PlannedCorrelations} records them. */
    public Set<String> refusedKeys() {
        return refusedKeys;
    }

    /** Whether a subquery stands in the WHERE of the query it is a subquery of. */
    private static boolean standsInWhere(final ParseTree node) {
        for (ParseTree at = node.getParent(); at != null; at = at.getParent()) {
            if (at instanceof FrostlakeParser.WhereClauseContext) {
                return true;
            }
            if (at instanceof FrostlakeParser.SelectClauseContext
                    || at instanceof FrostlakeParser.SelectStatementContext) {
                return false;
            }
        }
        return false;
    }

    /**
     * @param unpinned whether no outer name is read as a constant: a subquery kept through a table function is
     *                 refused over a one-row table too, whose every column holds one value
     */
    private RuntimeException judge(final ParseTree node, final Set<String> outerNames, final boolean unpinned) {
        unplacedAt = null;
        final FrostlakeParser.SelectStatementContext subquery;
        final boolean scalar;
        final Token at;
        if (node instanceof FrostlakeParser.ScalarSubqueryExprContext) {
            subquery = ((FrostlakeParser.ScalarSubqueryExprContext) node).selectStatement();
            scalar = true;
            at = SubqueryAnchor.of((FrostlakeParser.ScalarSubqueryExprContext) node);
        } else if (node instanceof FrostlakeParser.FunctionArgContext) {
            // A subquery written without parentheses as a call's argument, ABS(SELECT …), is a scalar one.
            subquery = ((FrostlakeParser.FunctionArgContext) node).selectStatement();
            scalar = true;
            at = subquery.getStart();
        } else if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            subquery = ((FrostlakeParser.InSubqueryExprContext) node).selectStatement();
            scalar = false;
            at = subquery.getStart();
        } else if (node instanceof FrostlakeParser.TupleInSubqueryExprContext) {
            subquery = ((FrostlakeParser.TupleInSubqueryExprContext) node).selectStatement();
            scalar = false;
            at = subquery.getStart();
        } else if (node instanceof FrostlakeParser.QuantifiedComparisonExprContext) {
            // A quantified comparison's query is judged as an IN's is, and refused at its quantifier, whatever the
            // comparison operator (live-verified).
            subquery = ((FrostlakeParser.QuantifiedComparisonExprContext) node).selectStatement();
            scalar = false;
            at = ((FrostlakeParser.QuantifiedComparisonExprContext) node).quantifier().getStart();
        } else {
            final FrostlakeParser.ExistsExprContext exists = (FrostlakeParser.ExistsExprContext) node;
            subquery = exists.selectStatement();
            scalar = false;
            at = exists.EXISTS().getSymbol();
        }
        // An outer join may extend a relation with NULLs its statistics do not see, so beside one no name is constant.
        final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, outerNames, relations,
            outerJoined || unpinned ? null : new CatalogRelationConstancy(executor, relations));
        if (rule.refusesBesideLateralQuery((ParserRuleContext) node, subquery, unpinned)) {
            // A lateral query joined in the subquery's FROM is planned only where the subquery is a join.
            final String refusedText = ParseTreeText.getOriginalText(subquery);
            refusedKeys.add(scalar ? PlannedCorrelations.valueKey(refusedText)
                : PlannedCorrelations.membershipKey(refusedText));
            judgedForItsAggregate = false;
            return rule.lateralRefusalUnplaced() ? new UnsupportedSubqueryException(
                SqlCompilationError.of("Unsupported subquery type cannot be evaluated")) : placedRefusal(at);
        }
        if (judgedForLateralOnly.contains(node)) {
            return null;
        }
        if (node instanceof FrostlakeParser.ExistsExprContext && subquery.orderByClause() != null
                && !rule.readsNoOuterName(subquery)) {
            // What an EXISTS reads of the outer row in its ORDER BY alone it never reads (see countedBodyText).
            final String unordered = rule.countedBodyText(subquery, true);
            final FrostlakeParser.SelectStatementContext run =
                unordered == null ? null : executor.subqueryStatement(unordered);
            if (run != null && run.orderByClause() == null && rule.readsNoOuterName(run)) {
                return null;
            }
        }
        final FrostlakeParser.FunctionCallExprContext havingAggregate =
            node instanceof FrostlakeParser.ScalarSubqueryExprContext
                ? HavingAggregateSubqueries.enclosingAggregate(node, executor) : null;
        if (havingAggregate != null && HavingAggregateSubqueries.settledAround(havingAggregate, executor)) {
            // The HAVING never plans it: an OR the aggregate stands under is settled TRUE.
            return null;
        }
        if (havingAggregate != null && HavingAggregateSubqueries.settledCount(executor, relations, havingAggregate,
                (FrostlakeParser.ScalarSubqueryExprContext) node)) {
            // A COUNT the table's statistics settle counts the subquery's rows, row by row.
            refusedKeys.add(PlannedCorrelations.answeredKey(ParseTreeText.getOriginalText(subquery)));
            return null;
        }
        if (havingAggregate != null && !rule.readsNoOuterName(subquery)) {
            // An aggregate of its own nests in the HAVING's once the subquery is decorrelated
            // (HavingAggregateSubqueries).
            final String nested = HavingAggregateSubqueries.refusal(executor, relations, havingAggregate,
                (FrostlakeParser.ScalarSubqueryExprContext) node);
            if (nested != null) {
                refusedKeys.add(PlannedCorrelations.valueKey(ParseTreeText.getOriginalText(subquery)));
                judgedForItsAggregate = false;
                return nested.isEmpty() ? placedRefusal(at) : new RuntimeException(nested);
            }
            if (HavingAggregateSubqueries.answered(executor, relations, havingAggregate,
                    (FrostlakeParser.ScalarSubqueryExprContext) node)) {
                // The HAVING computes it group by group (HavingAggregateSubqueries).
                return null;
            }
        }
        final FrostlakeParser.FunctionCallExprContext listAggregate =
            havingAggregate == null && node instanceof FrostlakeParser.ScalarSubqueryExprContext
                ? HavingAggregateSubqueries.enclosingListAggregate(node, executor) : null;
        if (listAggregate != null && !rule.readsNoOuterName(subquery)) {
            // A grouped select list computes it group by group under a test, as a HAVING does
            // (HavingAggregateSubqueries).
            final FrostlakeParser.ScalarSubqueryExprContext value = (FrostlakeParser.ScalarSubqueryExprContext) node;
            if (HavingAggregateSubqueries.answered(executor, relations, listAggregate, value)) {
                final RuntimeException ungrouped =
                    HavingAggregateSubqueries.ungroupedReference(executor, relations, listAggregate, value);
                if (ungrouped != null) {
                    refusedKeys.add(PlannedCorrelations.valueKey(ParseTreeText.getOriginalText(subquery)));
                    judgedForItsAggregate = false;
                }
                return ungrouped;
            }
            final String nested = HavingAggregateSubqueries.refusal(executor, relations, listAggregate, value);
            if (nested != null && !nested.isEmpty()) {
                refusedKeys.add(PlannedCorrelations.valueKey(ParseTreeText.getOriginalText(subquery)));
                judgedForItsAggregate = false;
                return new RuntimeException(nested);
            }
        }
        if (scalar && orderedInQualifyWindow(node) && !rule.readsNoOuterName(subquery)) {
            // A subquery reading the outer row as the ordering key of a window the QUALIFY reads is no join the plan
            // can make, whatever its shape, where the same key in a select list's window is answered (live-verified).
            refusedKeys.add(PlannedCorrelations.valueKey(ParseTreeText.getOriginalText(subquery)));
            judgedForItsAggregate = false;
            return placedRefusal(subquery.getStart());
        }
        final RuntimeException partitioned = scalar && !rule.readsNoOuterName(subquery)
            ? QualifyPartitionKey.refusal(node, relations) : null;
        if (partitioned != null) {
            // As the one partition key of an aggregate window the QUALIFY reads, it groups the window's argument,
            // which the plan refuses (see QualifyPartitionKey).
            refusedKeys.add(PlannedCorrelations.valueKey(ParseTreeText.getOriginalText(subquery)));
            judgedForItsAggregate = false;
            return partitioned;
        }
        final FrostlakeParser.InSubqueryExprContext in = node instanceof FrostlakeParser.InSubqueryExprContext
            ? (FrostlakeParser.InSubqueryExprContext) node : null;
        final FrostlakeParser.QuantifiedComparisonExprContext quantified =
            node instanceof FrostlakeParser.QuantifiedComparisonExprContext
                ? (FrostlakeParser.QuantifiedComparisonExprContext) node : null;
        // Under ANY or SOME a quantified query is a membership, under ALL a NOT IN; only an equality has the
        // subject an IN has.
        final FrostlakeParser.TupleInSubqueryExprContext rowIn =
            node instanceof FrostlakeParser.TupleInSubqueryExprContext
                ? (FrostlakeParser.TupleInSubqueryExprContext) node : null;
        final boolean any = quantified != null && quantified.quantifier().ALL() == null;
        final boolean semiJoin = in != null ? in.NOT() == null && whereConjunct(in)
            : rowIn != null ? rowIn.NOT() == null && whereConjunct(rowIn) : any && whereConjunct(quantified);
        final String subject = in != null ? ParseTreeText.getOriginalText(in.expression())
            : any && quantified.op.getType() == FrostlakeParser.EQ
                ? ParseTreeText.getOriginalText(quantified.expression(0)) : null;
        rule.quantifiedAs(in != null ? in.NOT() != null : quantified != null && !any,
            quantified != null && quantified.op.getType() != FrostlakeParser.NEQ,
            in != null ? !whereConjunct(in) : quantified != null && !whereConjunct(quantified));
        // A DELETE's or an UPDATE's WHERE is planned otherwise: DELETE FROM t WHERE EXISTS (SELECT 1 FROM i WHERE t.k
        // IS NULL) OR id = 99 is answered where the same filter of a query is refused (live-verified).
        // In a DELETE's or an UPDATE's WHERE only an EXISTS a searched CASE tests stands as a value: UPDATE tm SET a =
        // 1 WHERE CASE WHEN EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL) THEN TRUE END is refused at the EXISTS
        // (live-verified).
        rule.membershipStandsAsValue(judgingDml
            ? node instanceof FrostlakeParser.ExistsExprContext && testedByCase((ParserRuleContext) node)
            : in != null ? !whereConjunct(in)
            : quantified != null ? !whereConjunct(quantified) : rowIn != null ? !whereConjunct(rowIn)
            : node instanceof FrostlakeParser.ExistsExprContext && !whereExistence((ParserRuleContext) node));
        if (!(scalar ? rule.refusesScalar(subquery)
                : rule.refusesMembership(subquery, in != null || rowIn != null || quantified != null, semiJoin,
                    subject, in != null && in.NOT() != null || rowIn != null && rowIn.NOT() != null))
                && (!scalar && rule.fedMembership()
                    || !new NullableAntiJoins(executor, rule, relations).within(this).refuses(node))) {
            if (!scalar && rule.fedMembership()) {
                final FrostlakeParser.ExpressionContext probe = in != null ? in.expression()
                    : quantified != null ? quantified.expression(0) : null;
                if (probe != null && neverNull(probe) && itemNeverNull(subquery, 0)) {
                    // Neither side can be NULL: the plan is the plain anti-join, which reads no fed query.
                    refusedKeys.add(PlannedCorrelations.membershipKey(ParseTreeText.getOriginalText(subquery)));
                    judgedForItsAggregate = true;
                    return placedRefusal(at);
                }
                refusedKeys.add(PlannedCorrelations.fedKey(ParseTreeText.getOriginalText(subquery)));
            }
            if (scalar && !standsInWhere(node) && rule.outerReadDepth() == 1 && filtersByAggregateChain(subquery)) {
                refusedKeys.add(PlannedCorrelations.valueKey(ParseTreeText.getOriginalText(subquery)));
                judgedForItsAggregate = false;
                return placedRefusal(at);
            }
            return null;
        }
        // A membership test keeps the order the aggregate shape has: of several the last is reported.
        judgedForItsAggregate = !scalar || rule.refusedForItsAggregate();
        final String text = ParseTreeText.getOriginalText(subquery);
        refusedKeys.add(scalar ? PlannedCorrelations.valueKey(text) : PlannedCorrelations.membershipKey(text));
        final Function called = scalar ? SqlFunctionArgument.calledWith(executor, node) : null;
        if (called != null) {
            // Inside a SQL function's arguments the refusal names the function and gives no place.
            return UnsupportedSubqueryException.inside(called);
        }
        if (!scalar && rule.refusedForItsFeed()) {
            // A NOT IN or an ALL fed the outer row is refused where it stands, whatever it nests.
            return placedRefusal(at);
        }
        final Token antiJoin = !scalar && standsInWhere(node) ? NestedSubqueryRefusalPlace.antiJoinOf(subquery, rule)
            : null;
        if (antiJoin != null) {
            return placedRefusal(antiJoin);
        }
        final ParserRuleContext judgedNode = (ParserRuleContext) node;
        final Token nested = rule.outerReadDepth() == 2 ? NestedSubqueryRefusalPlace.of(judgedNode, subquery, rule)
            : null;
        if (nested != null) {
            return placedRefusal(nested);
        }
        if (rule.outerReadDepth() == 2 && standsInWhere(node)
                && NestedSubqueryRefusalPlace.unplacedAtDepthTwo(judgedNode, subquery, rule)) {
            // A WHERE's IN or EXISTS over plain rows whose own subquery reads the outer row is refused with no place
            // given, where one read from three levels in, a scalar one, one over an aggregate, and any of a select
            // list or a HAVING, is placed (live-verified) — unless the statement holds another subquery, see
            // refusal().
            unplacedAt = at;
            return new UnsupportedSubqueryException(
                SqlCompilationError.of("Unsupported subquery type cannot be evaluated"));
        }
        if (NestedSubqueryRefusalPlace.readsThroughAnExpressionQuery(judgedNode, subquery, rule)) {
            // One reading the outer row through a FROM-less query of its filter gives no place, beside another
            // subquery too (live-verified).
            return new UnsupportedSubqueryException(
                SqlCompilationError.of("Unsupported subquery type cannot be evaluated"));
        }
        return placedRefusal(at);
    }

    /**
     * Whether a subquery's WHERE holds an aggregated scalar subquery the account cannot evaluate because a query nested
     * in it reads the subquery's own row: beside a filter reading the outer row, {@code (SELECT COUNT(*) FROM i WHERE
     * i.k = o.k AND i.k = (SELECT MAX(k) FROM one WHERE one.k = (SELECT MAX(k) FROM nn WHERE nn.k = i.k)))} is refused
     * as the statement compiles, at the outermost of them (live-verified).
     */
    private boolean filtersByAggregateChain(final FrostlakeParser.SelectStatementContext subquery) {
        final FrostlakeParser.SelectClauseContext own = CorrelatedSubqueryRule.mainClause(subquery);
        if (own == null || own.whereClause() == null || own.tableExpression() == null
                || !own.tableExpression().joinClause().isEmpty()
                || !plainTables(own.tableExpression().tableReference())) {
            return false;
        }
        final Map<String, Table> read = new HashMap<>();
        final Set<String> names = new HashSet<>();
        for (final FrostlakeParser.TableReferenceContext reference : own.tableExpression().tableReference()) {
            final Table stored = executor.statisticsTable(reference.tableSource());
            if (stored == null || !stored.isCatalogResident()) {
                return false;
            }
            final String name = (reference.aliasName() != null ? ParseTreeText.getIdentifier(reference.aliasName())
                : reference.nonJoinKeywordIdentifier() != null
                    ? SqlIdentifiers.canonicalText(reference.nonJoinKeywordIdentifier().getText())
                    : stored.getName()).toUpperCase(Locale.ROOT);
            read.put(name, stored);
            for (final TableColumn column : stored.getColumns()) {
                final String columnName = column.getName().toUpperCase(Locale.ROOT);
                names.add(columnName);
                names.add(name + "." + columnName);
            }
        }
        for (final ParseTree nested : subqueries(own.whereClause().booleanExpr())) {
            final FrostlakeParser.SelectStatementContext query =
                nested instanceof FrostlakeParser.ScalarSubqueryExprContext ? selectOf(nested) : null;
            final FrostlakeParser.SelectClauseContext inner =
                query == null ? null : CorrelatedSubqueryRule.mainClause(query);
            if (inner == null) {
                continue;
            }
            final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, names, read,
                new CatalogRelationConstancy(executor, read));
            if (rule.aggregatesUngrouped(inner) && rule.refusesScalar(query) && rule.outerReadDepth() == 2) {
                return true;
            }
        }
        return false;
    }

    /**
     * The refusal of a subquery the account cannot evaluate, placed at a token of the text being compiled: where
     * that text stands in its statement, as a query an EXPLAIN compiles stands after the EXPLAIN's words (see
     * {@link ExpressionSource#place}).
     */
    private static UnsupportedSubqueryException placedRefusal(final Token at) {
        final SourcePosition place = ExpressionSource.place(at.getLine(), at.getCharPositionInLine());
        return UnsupportedSubqueryException.at(place.getLine(), place.getCharPositionInLine());
    }

    /** Whether a subquery stands in the ORDER BY of a window call the QUALIFY clause holds. */
    private static boolean orderedInQualifyWindow(final ParseTree node) {
        boolean ordering = false;
        for (ParseTree at = node.getParent(); at != null; at = at.getParent()) {
            if (at instanceof FrostlakeParser.OrderByClauseContext
                    && at.getParent() instanceof FrostlakeParser.OverClauseContext) {
                ordering = true;
            } else if (at instanceof FrostlakeParser.QualifyClauseContext) {
                return ordering;
            } else if (at instanceof FrostlakeParser.SelectStatementContext) {
                return false;
            }
        }
        return false;
    }

    /**
     * Whether a membership stands as a conjunct of the WHERE, through AND and parentheses, where a semi-join answers
     * it: {@code WHERE v IN (…) AND v > 0} does, {@code WHERE v IN (…) OR v = 2}, {@code WHERE NOT (v IN (…))},
     * {@code WHERE v IN (…) = FALSE}, a CASE and a select list do not (live-verified). A HAVING the planner moves
     * to the WHERE counts as one (see {@link #movesToWhere}).
     */
    private boolean whereConjunct(final ParserRuleContext membership) {
        ParserRuleContext at = membership.getParent();
        while (at instanceof FrostlakeParser.ValueExprContext || at instanceof FrostlakeParser.AndExprContext
                || at instanceof FrostlakeParser.ParenExprContext) {
            at = at.getParent();
        }
        return at instanceof FrostlakeParser.WhereClauseContext || at instanceof FrostlakeParser.HavingClauseContext
            && movesToWhere(((FrostlakeParser.HavingClauseContext) at).booleanExpr());
    }

    /** Whether a node stands in a WHEN condition of a searched CASE, outside any nested select. */
    private static boolean testedByCase(final ParserRuleContext node) {
        ParseTree from = node;
        for (ParseTree at = node.getParent(); at != null; at = at.getParent()) {
            if (at instanceof FrostlakeParser.SelectStatementContext) {
                return false;
            }
            if (at instanceof FrostlakeParser.WhenClauseContext
                    && at.getParent() instanceof FrostlakeParser.SearchedCaseExprContext
                    && ((FrostlakeParser.WhenClauseContext) at).booleanExpr(0) == from) {
                return true;
            }
            from = at;
        }
        return false;
    }

    /**
     * Whether an EXISTS stands as a conjunct of the WHERE, through AND, parentheses and NOT, where a semi-join or an
     * anti-join answers it: {@code WHERE NOT EXISTS (…)} and {@code WHERE NOT (EXISTS (…))} do, {@code WHERE EXISTS
     * (…) OR id = 1}, {@code WHERE EXISTS (…) = TRUE}, an ON, a HAVING and a select list do not (live-verified).
     */
    private static boolean whereExistence(final ParserRuleContext exists) {
        ParserRuleContext at = exists.getParent();
        while (at instanceof FrostlakeParser.ValueExprContext || at instanceof FrostlakeParser.AndExprContext
                || at instanceof FrostlakeParser.ParenExprContext || at instanceof FrostlakeParser.NotExprContext) {
            at = at.getParent();
        }
        return at instanceof FrostlakeParser.WhereClauseContext;
    }

    /**
     * Whether the planner moves a HAVING to the WHERE: it holds no aggregate call, no EXISTS and no scalar subquery
     * outside the selects nested in it. {@code GROUP BY v HAVING v IN (…) AND v > 0}, {@code … AND v IN (SELECT
     * g.id FROM g)} and an aggregate inside the IN's own select are moved; {@code … AND COUNT(*) > 0},
     * {@code HAVING MAX(v) IN (…)}, {@code … AND (SELECT COUNT(*) FROM g) > 0} and {@code … AND EXISTS (…)} are
     * not (live-verified).
     */
    private boolean movesToWhere(final ParseTree node) {
        if (node instanceof FrostlakeParser.ExistsExprContext || node instanceof FrostlakeParser.ScalarSubqueryExprContext
                || node instanceof FrostlakeParser.FunctionArgContext
                    && ((FrostlakeParser.FunctionArgContext) node).selectStatement() != null) {
            return false;
        }
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return true;
        }
        if (node instanceof FrostlakeParser.ExpressionContext
                && executor.hasAggregateFunctionInExpression((FrostlakeParser.ExpressionContext) node)) {
            return false;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!movesToWhere(node.getChild(i))) {
                return false;
            }
        }
        return true;
    }

    // ── what is judged ──────────────────────────────────────────────────────────────

    /**
     * Whether the query aggregates with no GROUP BY: it answers one row, so its ORDER BY is dropped and the
     * subqueries of its keys are never judged.
     */
    private boolean answersOneRow() {
        return clause.groupByClause() == null && (clause.havingClause() != null
            || UnreadColumnPruning.containsAggregate(clause.selectList(), executor.getFunctionRegistry()));
    }

    /** The clauses whose subqueries are judged, in live's order. */
    private List<ParseTree> judgedClauses() {
        final List<ParseTree> judged = new ArrayList<>();
        for (final FrostlakeParser.SelectItemContext item : clause.selectList().selectItem()) {
            judged.add(item);
        }
        final FrostlakeParser.WhereClauseContext where =
            itemsAlone ? null : ParseTreeText.getWhereClause(clause);
        // A derived relation's own WHERE is the statement's too once the relation is merged into it.
        if (where != null && !foldsToFalse(where.booleanExpr()) && !limitedToNothing()
                && !(body != null && body.whereClause() != null && foldsToFalse(body.whereClause().booleanExpr()))) {
            judged.add(where.booleanExpr());
        }
        if (clause.havingClause() != null && !foldsToFalse(clause.havingClause().booleanExpr())
                && !anyProvenFalse(clause.havingClause().booleanExpr())) {
            judged.add(clause.havingClause());
        }
        if (clause.qualifyClause() != null && !foldsToFalse(clause.qualifyClause().booleanExpr())) {
            judged.add(clause.qualifyClause());
        }
        if (statement.orderByClause() != null && statement.selectOperand().size() == 1 && !answersOneRow()) {
            judged.add(statement.orderByClause());
        }
        final List<ParseTree> holding = new ArrayList<>();
        for (final ParseTree node : judged) {
            if (!subqueries(node).isEmpty()) {
                holding.add(node);
            }
        }
        return holding;
    }

    /**
     * The scalar, IN, quantified and EXISTS subqueries {@code node} holds outside any nested select, in the order
     * written; a scalar one written without parentheses as a call's argument is its argument node.
     */
    /**
     * Whether a node is a {@code SYSTEM$TYPEOF} call, which types its argument and never runs it: a correlated
     * subquery inside it is no subquery the plan evaluates, so {@code SYSTEM$TYPEOF((SELECT x + t.n FROM o WHERE x =
     * 1.25))} answers {@code NUMBER(11,2)[SB2]} where the subquery alone is refused, in a select list or a WHERE
     * (live-verified).
     */
    private static boolean isTypeOfCall(final ParseTree node) {
        return node instanceof FrostlakeParser.SystemFuncExprContext && "SYSTEM$TYPEOF".equalsIgnoreCase(
                ((FrostlakeParser.SystemFuncExprContext) node).SYSTEM_FUNC().getText())
            || node instanceof FrostlakeParser.FunctionCallExprContext && "SYSTEM$TYPEOF".equalsIgnoreCase(
                ((FrostlakeParser.FunctionCallExprContext) node).functionName().getText());
    }

    private List<ParseTree> subqueries(final ParseTree node) {
        final List<ParseTree> found = new ArrayList<>();
        collectSubqueries(node, found);
        return found;
    }

    /**
     * The subqueries below a conditional no branch of which is settled that join a lateral query in their FROM:
     * read row by row as the others there are, they are still refused for that join (see
     * {@link CorrelatedSubqueryRule#refusesBesideLateralQuery}).
     */
    private void collectLateralHolders(final ParseTree node, final List<ParseTree> into) {
        if (node instanceof FrostlakeParser.SelectStatementContext
                || node instanceof FrostlakeParser.LambdaFunctionContext) {
            return;
        }
        final List<ParseTree> here = new ArrayList<>();
        for (int i = 0; i < node.getChildCount(); i++) {
            final ParseTree child = node.getChild(i);
            if (child instanceof FrostlakeParser.ScalarSubqueryExprContext
                    || child instanceof FrostlakeParser.ExistsExprContext
                    || child instanceof FrostlakeParser.InSubqueryExprContext
                    || child instanceof FrostlakeParser.TupleInSubqueryExprContext
                    || child instanceof FrostlakeParser.QuantifiedComparisonExprContext
                        && ((FrostlakeParser.QuantifiedComparisonExprContext) child).selectStatement() != null) {
                here.add(child);
            } else {
                collectLateralHolders(child, into);
            }
        }
        for (final ParseTree holder : here) {
            judgedForLateralOnly.add(holder);
            into.add(holder);
        }
    }

    private void collectSubqueries(final ParseTree node, final List<ParseTree> into) {
        if (node instanceof FrostlakeParser.ScalarSubqueryExprContext || node instanceof FrostlakeParser.ExistsExprContext
                || node instanceof FrostlakeParser.InSubqueryExprContext
                || node instanceof FrostlakeParser.TupleInSubqueryExprContext
                || node instanceof FrostlakeParser.QuantifiedComparisonExprContext
                    && ((FrostlakeParser.QuantifiedComparisonExprContext) node).selectStatement() != null
                || node instanceof FrostlakeParser.FunctionArgContext
                    && ((FrostlakeParser.FunctionArgContext) node).selectStatement() != null) {
            into.add(node);
            return;
        }
        if (node instanceof FrostlakeParser.SelectStatementContext
                || node instanceof FrostlakeParser.LambdaFunctionContext || isTypeOfCall(node)) {
            return;
        }
        if (isConditional(node)) {
            final List<ParseTree> taken = takenOperands(node);
            if (settlesToOneValue(node) || testedOverNoNull(node)) {
                // A conditional whose every result is one constant folds to it before its conditions are judged; only
                // a subquery reading the outer row, in an operand a constant does not pass over, is judged still:
                // IFF(k NOT IN (SELECT k FROM w3), TRUE, TRUE) is answered where IFF(EXISTS (SELECT 1 FROM i WHERE
                // o.k IS NULL), 1, 1) is refused (live-verified). A simple CASE folds whole: CASE EXISTS (…) WHEN TRUE
                // THEN 1 ELSE 1 END is answered (live-verified).
                collectLateralHolders(node, into);
                if (isSimpleCase(node)) {
                    return;
                }
                final List<ParseTree> held = new ArrayList<>();
                if (taken != null) {
                    for (final ParseTree operand : taken) {
                        collectSubqueries(operand, held);
                    }
                } else {
                    for (int i = 0; i < node.getChildCount(); i++) {
                        collectSubqueries(node.getChild(i), held);
                    }
                }
                final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, outerNames());
                for (final ParseTree subquery : held) {
                    if (rule.readsOuterName(selectOf(subquery))) {
                        judgedForLateralOnly.remove(subquery);
                        if (!into.contains(subquery)) {
                            into.add(subquery);
                        }
                    }
                }
                return;
            }
            if (taken != null) {
                for (final ParseTree operand : taken) {
                    collectSubqueries(operand, into);
                }
            } else {
                collectLateralHolders(node, into);
                final ParseTree first = firstEvaluated(node);
                if (first != null) {
                    // What a conditional reads first is evaluated for every row, whatever no constant decides: CASE
                    // WHEN EXISTS (SELECT 1 FROM i WHERE o.k IS NULL) THEN TRUE END, CASE EXISTS (…) WHEN TRUE THEN 1
                    // END and IFF(EXISTS (…), 1, 0) are judged as the EXISTS standing alone is (live-verified).
                    final List<ParseTree> evaluated = new ArrayList<>();
                    collectSubqueries(first, evaluated);
                    judgedForLateralOnly.removeAll(evaluated);
                }
            }
            return;
        }
        if (foldsToNullBesideAnOperand(node) || foldsToNullOverAnOperand(node)) {
            return;
        }
        if (node instanceof FrostlakeParser.OrExprContext || node instanceof FrostlakeParser.AndExprContext) {
            final ParseTree left = node.getChild(0);
            final ParseTree right = node.getChild(2);
            final List<ParseTree> leftHeld = new ArrayList<>();
            final List<ParseTree> rightHeld = new ArrayList<>();
            collectSubqueries(left, leftHeld);
            collectSubqueries(right, rightHeld);
            final Boolean settling = Boolean.valueOf(node instanceof FrostlakeParser.OrExprContext);
            if (leftHeld.isEmpty() && !rightHeld.isEmpty() && settles(left, settling)) {
                // A lateral query joined in a subquery's FROM is still refused while the statement compiles.
                collectLateralHolders(right, into);
                return;
            }
            if (rightHeld.isEmpty() && !leftHeld.isEmpty() && settles(right, settling)) {
                collectLateralHolders(left, into);
                return;
            }
            into.addAll(leftHeld);
            into.addAll(rightHeld);
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectSubqueries(node.getChild(i), into);
        }
    }

    /**
     * Whether a constant or the statistics of the one table it reads settle a side of an OR TRUE for every row
     * ({@code settling} TRUE), or a side of an AND FALSE. The whole is settled then, and live does not judge a
     * subquery on the other side: {@code a = 1 OR EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)} over a table whose
     * every a is 1, {@code a > 1 OR EXISTS (…)} over a's of 2 to 5 and {@code a = 1 AND EXISTS (…)} over a's that are
     * never 1 are answered, where {@code a = 1 OR EXISTS (…)} over the latter is refused (live-verified).
     */
    private boolean settles(final ParseTree side, final Boolean settling) {
        return side instanceof FrostlakeParser.BooleanExprContext
            && settling.equals(decided((ParserRuleContext) side));
    }

    /**
     * The operand a conditional no constant decides reads first: a searched CASE's first WHEN condition, a simple CASE's
     * subject, IFF's condition; null for any other node.
     */
    private static ParseTree firstEvaluated(final ParseTree node) {
        if (node instanceof FrostlakeParser.CaseExprContext) {
            final FrostlakeParser.CaseExpressionContext written = ((FrostlakeParser.CaseExprContext) node).caseExpression();
            if (written instanceof FrostlakeParser.SimpleCaseExprContext) {
                return ((FrostlakeParser.SimpleCaseExprContext) written).expression();
            }
            if (written instanceof FrostlakeParser.SearchedCaseExprContext
                    && !((FrostlakeParser.SearchedCaseExprContext) written).whenClause().isEmpty()) {
                return ((FrostlakeParser.SearchedCaseExprContext) written).whenClause(0).booleanExpr(0);
            }
            return null;
        }
        if (node instanceof FrostlakeParser.FunctionCallExprContext) {
            final FrostlakeParser.FunctionCallExprContext call = (FrostlakeParser.FunctionCallExprContext) node;
            if ("IFF".equals(call.functionName().getText().toUpperCase(Locale.ROOT)) && call.functionArgList() != null
                    && !call.functionArgList().functionArg().isEmpty()) {
                return call.functionArgList().functionArg(0);
            }
        }
        return null;
    }

    /**
     * Whether a node is a GREATEST or a LEAST one of whose arguments is a constant that folds to NULL, or a BETWEEN
     * whose subject is. The whole is NULL then, as an operator over one is, and live does not judge a subquery among
     * the other operands: {@code GREATEST(NULL, (SELECT …))}, {@code LEAST(CASE WHEN FALSE THEN 1 END, (SELECT …))}
     * and {@code NULL NOT BETWEEN 1 AND (SELECT …)} are answered, where {@code 1 BETWEEN NULL AND (SELECT …)} and
     * {@code GREATEST_IGNORE_NULLS(NULL, (SELECT …))} are judged (live-verified).
     */
    private boolean foldsToNullOverAnOperand(final ParseTree node) {
        if (node instanceof FrostlakeParser.BetweenExprContext) {
            return foldsToNull(((FrostlakeParser.BetweenExprContext) node).expression(0));
        }
        if (!(node instanceof FrostlakeParser.FunctionCallExprContext)) {
            return false;
        }
        final FrostlakeParser.FunctionCallExprContext call = (FrostlakeParser.FunctionCallExprContext) node;
        final String name = call.functionName().getText().toUpperCase(Locale.ROOT);
        if ((!"GREATEST".equals(name) && !"LEAST".equals(name)) || call.functionArgList() == null) {
            return false;
        }
        for (final FrostlakeParser.FunctionArgContext arg : call.functionArgList().functionArg()) {
            if (foldsToNull(arg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a node is an arithmetic operator, a comparison or a {@code ||} one of whose operands is a constant
     * that folds to NULL. The whole operation is NULL then, and live does not judge a subquery that is its other
     * operand: {@code CASE WHEN FALSE THEN 1 END + (SELECT …)} and {@code NULL || (SELECT …)} are answered, where
     * {@code 1 + (SELECT …)} and {@code COALESCE(NULL, (SELECT …))} are judged (live-verified).
     */
    private boolean foldsToNullBesideAnOperand(final ParseTree node) {
        if (node.getChildCount() != 3 || !(node.getChild(1) instanceof TerminalNode)
                || !(node.getChild(0) instanceof ParserRuleContext) || !(node.getChild(2) instanceof ParserRuleContext)) {
            return false;
        }
        final int operator = ((TerminalNode) node.getChild(1)).getSymbol().getType();
        if (!NULL_PROPAGATING_OPERATORS.contains(Integer.valueOf(operator))) {
            return false;
        }
        return foldsToNull((ParserRuleContext) node.getChild(0)) || foldsToNull((ParserRuleContext) node.getChild(2));
    }

    /** Whether an operand is a constant - a CASE or a call over constants among them - that folds to NULL. */
    private boolean foldsToNull(final ParserRuleContext operand) {
        try {
            final Expression parsed = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(operand));
            if (!isConstantOrDecided(parsed)) {
                return false;
            }
            return new ExpressionEvaluator(new Table("DUMMY", new ArrayList<TableColumn>(), false),
                executor.getFunctionRegistry(), executor.getCatalog(), executor)
                .evaluate(parsed, new Row(new Object[0])) == null;
        } catch (final RuntimeException unfoldable) {
            return false;
        }
    }

    /** {@link #isConstant}, or a CASE or one of the calls that may fold to NULL, every operand of which is one. */
    private static boolean isConstantOrDecided(final Expression expr) {
        if (isConstant(expr)) {
            return true;
        }
        if (expr instanceof CaseExpression) {
            final CaseExpression written = (CaseExpression) expr;
            if (written.getElseExpression() != null && !isConstantOrDecided(written.getElseExpression())) {
                return false;
            }
            for (final WhenClause when : written.getWhenClauses()) {
                if (!isConstantOrDecided(when.getCondition()) || !isConstantOrDecided(when.getResult())) {
                    return false;
                }
            }
            return true;
        }
        if (expr instanceof FunctionCallExpression) {
            final FunctionCallExpression call = (FunctionCallExpression) expr;
            if (call.getNameExpression() != null || call.getFunctionName() == null
                    || !NULL_DECIDING_CALLS.contains(call.getFunctionName().toUpperCase(Locale.ROOT))) {
                return false;
            }
            for (final Expression argument : call.getArguments()) {
                if (!isConstantOrDecided(argument)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * A CASE or a conditional call. Live folds a branch the statistics settle before it judges a subquery in
     * it — {@code IFF(id > 0, 1, (SELECT …))} over positive ids and {@code NVL(id, (SELECT …))} over a column
     * holding no NULL are answered — so a subquery in one is left to the row that reaches it, unless a constant
     * or the statistics decide the branch (see {@link #takenOperands}).
     */
    private static boolean isConditional(final ParseTree node) {
        if (node instanceof FrostlakeParser.CaseExprContext) {
            return true;
        }
        if (!(node instanceof FrostlakeParser.FunctionCallExprContext)) {
            return false;
        }
        final String name = ((FrostlakeParser.FunctionCallExprContext) node).functionName().getText().toUpperCase(Locale.ROOT);
        return CONDITIONAL_CALLS.contains(name);
    }

    /**
     * The operands of a conditional that a constant decides, each certainly evaluated, so a subquery in one is
     * judged with the statement (live-verified): the condition and the chosen branch of IFF and of a searched
     * CASE ({@code IFF(1 = 0, 1, (SELECT …))} judges the subquery, {@code IFF(1 = 0, (SELECT …), 1)} does not),
     * NVL2's first operand and its chosen branch, the operands of COALESCE, NVL and IFNULL up to the first
     * that folds to a value or that no constant settles ({@code NVL(NULL, (SELECT …))} judges it,
     * {@code COALESCE(1, (SELECT …))} does not), and the branch a simple CASE or a DECODE over constants takes
     * ({@code CASE 1 WHEN 1 THEN (SELECT …) END}, {@code DECODE(1, 1, (SELECT …))}). A condition of IFF or of a
     * searched CASE that the statistics of the one table it reads settle decides its branch as a constant does:
     * {@code CASE WHEN id > 0 THEN (SELECT …) ELSE 1 END} over positive ids judges the subquery. Null where
     * neither decides anything.
     */
    private List<ParseTree> takenOperands(final ParseTree conditional) {
        final List<ParseTree> taken = new ArrayList<>();
        if (conditional instanceof FrostlakeParser.CaseExprContext) {
            final FrostlakeParser.CaseExpressionContext written = ((FrostlakeParser.CaseExprContext) conditional).caseExpression();
            if (written instanceof FrostlakeParser.SimpleCaseExprContext) {
                return takenOfSimpleCase((FrostlakeParser.SimpleCaseExprContext) written);
            }
            if (!(written instanceof FrostlakeParser.SearchedCaseExprContext)) {
                return null;
            }
            final FrostlakeParser.SearchedCaseExprContext searched = (FrostlakeParser.SearchedCaseExprContext) written;
            for (final FrostlakeParser.WhenClauseContext when : searched.whenClause()) {
                final Object condition = decided(when.booleanExpr(0));
                if (condition == NOT_CONSTANT) {
                    if (!taken.isEmpty()) {
                        // Reached past conditions the statistics settle, it is evaluated for every row.
                        taken.add(when.booleanExpr(0));
                    }
                    return taken.isEmpty() ? null : taken;
                }
                taken.add(when.booleanExpr(0));
                if (Boolean.TRUE.equals(condition)) {
                    taken.add(when.booleanExpr(1));
                    return taken;
                }
            }
            if (searched.booleanExpr() != null) {
                taken.add(searched.booleanExpr());
            }
            return taken;
        }
        final FrostlakeParser.FunctionCallExprContext call = (FrostlakeParser.FunctionCallExprContext) conditional;
        final List<FrostlakeParser.FunctionArgContext> args = call.functionArgList() == null
            ? new ArrayList<FrostlakeParser.FunctionArgContext>() : call.functionArgList().functionArg();
        final String name = call.functionName().getText().toUpperCase(Locale.ROOT);
        if ("IFF".equals(name) || "NVL2".equals(name)) {
            if (args.size() != 3) {
                return null;
            }
            final Object decider = "IFF".equals(name) ? decided(args.get(0)) : folded(args.get(0), executor);
            if (decider == NOT_CONSTANT || ("IFF".equals(name) && decider != null && !(decider instanceof Boolean))) {
                return null;
            }
            taken.add(args.get(0));
            taken.add("IFF".equals(name) ? (Boolean.TRUE.equals(decider) ? args.get(1) : args.get(2))
                : (decider != null ? args.get(1) : args.get(2)));
            return taken;
        }
        if ("COALESCE".equals(name) || "NVL".equals(name) || "IFNULL".equals(name)) {
            for (final FrostlakeParser.FunctionArgContext arg : args) {
                taken.add(arg);
                final Object value = folded(arg, executor);
                if (value != null) {
                    return taken;
                }
            }
            return taken;
        }
        if ("DECODE".equals(name) && args.size() >= 3) {
            return takenOfDecode(args);
        }
        return null;
    }

    /** {@link #takenOperands} for a simple CASE: its subject, the values compared up to the one it equals, that branch. */
    private List<ParseTree> takenOfSimpleCase(final FrostlakeParser.SimpleCaseExprContext simple) {
        final Object subject = folded(simple.expression(), executor);
        if (subject == NOT_CONSTANT) {
            return null;
        }
        final List<ParseTree> taken = new ArrayList<>();
        taken.add(simple.expression());
        for (final FrostlakeParser.WhenClauseContext when : simple.whenClause()) {
            final Object value = folded(when.booleanExpr(0), executor);
            if (value == NOT_CONSTANT) {
                return taken;
            }
            taken.add(when.booleanExpr(0));
            if (subject != null && value != null && ValueComparisons.compareValues(subject, value) == 0) {
                taken.add(when.booleanExpr(1));
                return taken;
            }
        }
        if (simple.booleanExpr() != null) {
            taken.add(simple.booleanExpr());
        }
        return taken;
    }

    /** {@link #takenOperands} for a DECODE, which also takes a NULL for a NULL. */
    private List<ParseTree> takenOfDecode(final List<FrostlakeParser.FunctionArgContext> args) {
        final Object subject = folded(args.get(0), executor);
        if (subject == NOT_CONSTANT) {
            return null;
        }
        final List<ParseTree> taken = new ArrayList<>();
        taken.add(args.get(0));
        int at = 1;
        for (; at + 1 < args.size(); at += 2) {
            final Object value = folded(args.get(at), executor);
            if (value == NOT_CONSTANT) {
                return taken;
            }
            taken.add(args.get(at));
            if (subject == null ? value == null
                    : value != null && ValueComparisons.compareValues(subject, value) == 0) {
                taken.add(args.get(at + 1));
                return taken;
            }
        }
        if (at < args.size()) {
            taken.add(args.get(at));
        }
        return taken;
    }

    /**
     * What decides a condition: the value a constant folds to, else what the statistics of the one table it reads
     * prove of every row, else {@link #NOT_CONSTANT}. Beside an outer join, whose NULL-extended rows the statistics
     * do not describe, only a constant decides.
     */
    private Object decided(final ParserRuleContext condition) {
        final Object constant = folded(condition, executor);
        if (constant != NOT_CONSTANT || outerJoined || !subqueries(condition).isEmpty()) {
            return constant;
        }
        final Set<Table> read = new HashSet<>();
        if (!tablesRead(condition, read, relations) || read.size() != 1) {
            return NOT_CONSTANT;
        }
        try {
            final Boolean verdict = new CountStatisticsBound(executor, clause, read.iterator().next(), relations, null,
                false, null).verdictOver(ExpressionEvaluator.parse(ParseTreeText.getOriginalText(condition)));
            return verdict == null ? NOT_CONSTANT : verdict;
        } catch (final RuntimeException unprovable) {
            return NOT_CONSTANT;
        }
    }

    /**
     * The value an operand folds to when it is a constant — literals and the operators and casts over them, no
     * column and no subquery — or {@link #NOT_CONSTANT}. A constant that faults is no constant here: the
     * evaluation reports it.
     */
    private static Object folded(final ParserRuleContext operand, final QueryExecutor executor) {
        try {
            final Expression parsed = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(operand));
            if (!isConstant(parsed)) {
                return NOT_CONSTANT;
            }
            return new ExpressionEvaluator(new Table("DUMMY", new ArrayList<TableColumn>(), false),
                executor.getFunctionRegistry(), executor.getCatalog(), executor).evaluate(parsed, new Row(new Object[0]));
        } catch (final RuntimeException unfoldable) {
            return NOT_CONSTANT;
        }
    }

    // ── pruning ─────────────────────────────────────────────────────────────────────

    private boolean pruned() {
        if (pruned == null) {
            pruned = decidePruned();
        }
        return pruned;
    }

    private boolean decidePruned() {
        final FrostlakeParser.WhereClauseContext where = ParseTreeText.getWhereClause(clause);
        final List<FrostlakeParser.BooleanExprContext> conjuncts = new ArrayList<>();
        if (where != null) {
            collectConjuncts(where.booleanExpr(), conjuncts);
        }
        for (final FrostlakeParser.BooleanExprContext conjunct : conjuncts) {
            if (isFalseOrNullLiteral(conjunct)) {
                return true;
            }
        }
        if (outerJoined) {
            return false;
        }
        for (final FrostlakeParser.JoinClauseContext join : clause.tableExpression().joinClause()) {
            if (join.booleanExpr() != null && join.NATURAL() == null
                    && (join.joinType() == null || join.joinType().INNER() != null)) {
                collectConjuncts(join.booleanExpr(), conjuncts);
            }
        }
        for (final FrostlakeParser.BooleanExprContext conjunct : conjuncts) {
            if (provenFalse(conjunct, clause, relations)
                    || new AggregateComparisonRange(executor).rulesOut(conjunct, relations)) {
                return true;
            }
        }
        return body != null && prunedOverDerived(where);
    }

    /**
     * What prunes a statement over a derived relation beside what prunes one over a table: its own constant
     * conjunct folding to FALSE, its {@code LIMIT 0} while the relation has no limit of its own, and the
     * relation's own WHERE, by the rules the statement's WHERE prunes a table's scan by.
     */
    private boolean prunedOverDerived(final FrostlakeParser.WhereClauseContext where) {
        if (where != null && foldsToFalse(where.booleanExpr())) {
            return true;
        }
        if (limitedToNothing() && bodyStatement.limitClause() == null && bodyStatement.fetchClause() == null
                && body.topClause() == null) {
            return true;
        }
        return bodyPruned();
    }

    /** Whether the derived relation's own WHERE prunes its table's scan, as a statement's WHERE prunes a table's. */
    private boolean bodyPruned() {
        if (body.whereClause() == null) {
            return false;
        }
        final List<FrostlakeParser.BooleanExprContext> conjuncts = new ArrayList<>();
        collectConjuncts(body.whereClause().booleanExpr(), conjuncts);
        for (final FrostlakeParser.BooleanExprContext conjunct : conjuncts) {
            if (isFalseOrNullLiteral(conjunct) || provenFalse(conjunct, body, bodyRelations)) {
                return true;
            }
        }
        return false;
    }

    /** Whether every table in the FROM holds at most one row: live then reads the subquery row by row. */
    private boolean readRowByRow() {
        for (final Table relation : relations.values()) {
            final long rows = executor.storedRowCount(relation);
            if (rows < 0 || rows > 1) {
                return false;
            }
        }
        return true;
    }

    private static void collectConjuncts(final FrostlakeParser.BooleanExprContext predicate,
                                         final List<FrostlakeParser.BooleanExprContext> into) {
        if (predicate instanceof FrostlakeParser.AndExprContext) {
            collectConjuncts(((FrostlakeParser.AndExprContext) predicate).booleanExpr(0), into);
            collectConjuncts(((FrostlakeParser.AndExprContext) predicate).booleanExpr(1), into);
            return;
        }
        final FrostlakeParser.BooleanExprContext inner = parenthesized(predicate);
        if (inner != null) {
            collectConjuncts(inner, into);
            return;
        }
        into.add(predicate);
    }

    /** The predicate a bracketed predicate holds, or null for any other. */
    private static FrostlakeParser.BooleanExprContext parenthesized(final FrostlakeParser.BooleanExprContext predicate) {
        if (predicate instanceof FrostlakeParser.ValueExprContext
                && ((FrostlakeParser.ValueExprContext) predicate).expression() instanceof FrostlakeParser.ParenExprContext) {
            return ((FrostlakeParser.ParenExprContext) ((FrostlakeParser.ValueExprContext) predicate).expression())
                .booleanExpr();
        }
        return null;
    }

    private static boolean isFalseOrNullLiteral(final FrostlakeParser.BooleanExprContext conjunct) {
        if (!(conjunct instanceof FrostlakeParser.ValueExprContext)
                || !(((FrostlakeParser.ValueExprContext) conjunct).expression() instanceof FrostlakeParser.LiteralExprContext)) {
            return false;
        }
        final FrostlakeParser.LiteralContext literal =
            ((FrostlakeParser.LiteralExprContext) ((FrostlakeParser.ValueExprContext) conjunct).expression()).literal();
        return literal.FALSE() != null || literal.NULL() != null;
    }

    /**
     * Whether a filter's constant conjunct — literals and the operators and casts over them, no column and no
     * subquery — folds to FALSE, which drops the subqueries the filter holds. A NULL does not.
     */
    private boolean foldsToFalse(final FrostlakeParser.BooleanExprContext filter) {
        final List<FrostlakeParser.BooleanExprContext> conjuncts = new ArrayList<>();
        collectConjuncts(filter, conjuncts);
        for (final FrostlakeParser.BooleanExprContext conjunct : conjuncts) {
            try {
                final Expression folded = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(conjunct));
                if (!isConstant(folded)) {
                    continue;
                }
                final Object value = new ExpressionEvaluator(table, executor.getFunctionRegistry(), executor.getCatalog(),
                    executor).evaluate(folded, new Row(new Object[table.columnCount()]));
                if (Boolean.FALSE.equals(value)) {
                    return true;
                }
            } catch (final RuntimeException unfoldable) {
                // a constant that faults is left to the evaluation, which reports it
            }
        }
        return false;
    }

    static boolean isConstant(final Expression expr) {
        if (expr instanceof LiteralExpression) {
            return true;
        }
        if (expr instanceof CastExpression) {
            return isConstant(((CastExpression) expr).getExpression());
        }
        if (expr instanceof UnaryOperationExpression) {
            return isConstant(((UnaryOperationExpression) expr).getOperand());
        }
        if (expr instanceof BinaryOperationExpression) {
            final BinaryOperationExpression binary = (BinaryOperationExpression) expr;
            return isConstant(binary.getLeft()) && isConstant(binary.getRight())
                && (binary.getEscape() == null || isConstant(binary.getEscape()));
        }
        return false;
    }

    /** Whether an operand as written is a constant (see {@link #isConstant}). */
    private static boolean isConstantText(final ParserRuleContext operand) {
        try {
            return isConstant(ExpressionEvaluator.parse(ParseTreeText.getOriginalText(operand)));
        } catch (final RuntimeException unread) {
            return false;
        }
    }

    /** Whether a top-level conjunct of {@code filter} is proven false of every row (see {@link #provenFalse}). */
    private boolean anyProvenFalse(final FrostlakeParser.BooleanExprContext filter) {
        final List<FrostlakeParser.BooleanExprContext> conjuncts = new ArrayList<>();
        collectConjuncts(filter, conjuncts);
        for (final FrostlakeParser.BooleanExprContext conjunct : conjuncts) {
            if (provenFalse(conjunct, clause, relations)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the statement is limited to no row, {@code LIMIT 0}, which drops the subqueries its WHERE holds. */
    private boolean limitedToNothing() {
        final FrostlakeParser.LimitClauseContext limit = statement.limitClause();
        return limit != null && !limit.INTEGER_LITERAL().isEmpty() && limit.getChild(1) == limit.INTEGER_LITERAL(0)
            && new BigInteger(limit.INTEGER_LITERAL(0).getText()).signum() == 0;
    }

    /**
     * Whether a conjunct reads the columns of exactly one table, whose statistics prove it false of every row.
     *
     * @param reading the select whose filter the conjunct is part of
     * @param named   that select's relations, keyed by the names it gives each
     */
    private boolean provenFalse(final FrostlakeParser.BooleanExprContext conjunct,
                                final FrostlakeParser.SelectClauseContext reading, final Map<String, Table> named) {
        for (final ParseTree subquery : subqueries(conjunct)) {
            // Only a subquery the planner folds to a constant leaves the conjunct to the statistics.
            if (!(subquery instanceof FrostlakeParser.ScalarSubqueryExprContext) || !ConstantSubqueries.folds(executor,
                    new SubqueryExpression(ParseTreeText.getOriginalText(
                        ((FrostlakeParser.ScalarSubqueryExprContext) subquery).selectStatement())))) {
                return false;
            }
        }
        final Set<Table> read = new HashSet<>();
        if (!tablesRead(conjunct, read, named) || read.size() != 1) {
            return false;
        }
        final Table reads = read.iterator().next();
        try {
            final CountStatisticsBound statistics =
                new CountStatisticsBound(executor, reading, reads, named, null, false, null);
            return Boolean.FALSE.equals(
                statistics.verdictOver(ExpressionEvaluator.parse(ParseTreeText.getOriginalText(conjunct))));
        } catch (final RuntimeException unprovable) {
            return false;
        }
    }

    /**
     * The tables whose columns {@code node} reads outside any nested select, into {@code into}; false when a
     * name reaches no single table of the FROM clause.
     */
    private static boolean tablesRead(final ParseTree node, final Set<Table> into, final Map<String, Table> named) {
        if (node instanceof FrostlakeParser.SelectStatementContext || node instanceof FrostlakeParser.LambdaFunctionContext) {
            return true;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final Table owner = ownerOf(((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName(), named);
            if (owner == null) {
                return false;
            }
            into.add(owner);
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!tablesRead(node.getChild(i), into, named)) {
                return false;
            }
        }
        return true;
    }

    /** The one FROM table a column reference reads: the one its qualifier names, or the only one holding the name. */
    private static Table ownerOf(final FrostlakeParser.QualifiedNameContext name, final Map<String, Table> named) {
        final String[] parts = ParseTreeText.qualifiedNameParts(name);
        final String column = parts[parts.length - 1];
        if (parts.length == 2) {
            final Table owner = named.containsKey(parts[0]) ? named.get(parts[0])
                : named.get(parts[0].toUpperCase(Locale.ROOT));
            return owner != null && owner.hasColumn(column) ? owner : null;
        }
        if (parts.length != 1) {
            return null;
        }
        Table owner = null;
        for (final Table relation : new HashSet<>(named.values())) {
            if (relation.hasColumn(column)) {
                if (owner != null) {
                    return null;
                }
                owner = relation;
            }
        }
        return owner;
    }

    // ── scope ───────────────────────────────────────────────────────────────────────

    /**
     * The names the evaluated row offers a subquery, upper-cased as the row's own bindings are: each column
     * bare, qualified by its table's name, and qualified by the name the FROM clause gives its table.
     */
    private Set<String> outerNames() {
        final Set<String> names = new HashSet<>(
            executor.groupedSubqueryAggregateKeys(clause, table, relations, new ArrayList<>(relations.values())));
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

    // ── shape ───────────────────────────────────────────────────────────────────────

    private static boolean plainTables(final List<FrostlakeParser.TableReferenceContext> references) {
        for (final FrostlakeParser.TableReferenceContext reference : references) {
            if (!plainTable(reference)) {
                return false;
            }
        }
        return true;
    }

    /** A catalog table named as written: no LATERAL, column list, PIVOT, UNPIVOT, SAMPLE or time travel. */
    static boolean plainTable(final FrostlakeParser.TableReferenceContext reference) {
        final FrostlakeParser.TableSourceContext source = reference.tableSource();
        return reference.LATERAL() == null && reference.identifierList() == null && reference.pivotClause() == null
            && reference.unpivotClause() == null && reference.matchRecognizeClause() == null && reference.sampleClause() == null && source != null
            && source.tableQualifiedName() != null && source.timeTravelClause() == null;
    }

    private static boolean holds(final ParseTree node, final Class<?> kind) {
        if (kind.isInstance(node)) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holds(node.getChild(i), kind)) {
                return true;
            }
        }
        return false;
    }
}
