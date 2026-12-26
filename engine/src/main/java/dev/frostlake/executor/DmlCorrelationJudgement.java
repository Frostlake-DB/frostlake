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
import dev.frostlake.parser.SyntaxErrorListener;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * The correlated subqueries a DELETE's or an UPDATE's WHERE holds, judged as the account judges them when it compiles
 * the statement, before any row is read: as the WHERE of a query over the target alone (see
 * {@link CorrelationPlanJudgement}). So a target of no row, or of one, spares only what it spares that query, and an
 * EXPLAIN of the statement is refused at the same place: {@code DELETE FROM t WHERE id IN (SELECT MAX(v) + t.id FROM g
 * WHERE FALSE)} over an empty {@code t} is refused at the subquery's SELECT, and so is
 * {@code EXPLAIN UPDATE t SET y = 1 WHERE id = (SELECT v FROM g WHERE g.id = t.id)} over two rows (live-verified).
 *
 * <p>The WHERE is read in place: the statement's text is read again with everything before the WHERE replaced by a
 * query over the target, which stands where those words stood, so every token of the WHERE keeps its line and its
 * position. The catalog tables a FROM or a USING lists beside the target stand in that query's FROM; a statement
 * reading any other source, or joining them, keeps the judgement its rows make as they reach the subquery.
 */
final class DmlCorrelationJudgement {

    private DmlCorrelationJudgement() {
    }

    /**
     * Refuses the statement for the first subquery of its WHERE the account cannot evaluate, as a query's plan does.
     *
     * @param executor the executor
     * @param table    the statement's target
     * @param target   the target's name as written
     * @param alias    the target's alias as written, or null
     * @param where    the statement's WHERE, or null
     * @param sources  the sources its FROM or its USING lists
     * @param joins    the joins written after them
     */
    static void require(final QueryExecutor executor, final Table table, final FrostlakeParser.ObjectNameContext target,
                        final FrostlakeParser.IdentifierContext alias, final FrostlakeParser.WhereClauseContext where,
                        final List<FrostlakeParser.TableReferenceContext> sources,
                        final List<FrostlakeParser.JoinClauseContext> joins) {
        if (where == null || !holdsSubquery(where)) {
            return;
        }
        final Map<String, Table> relations = relationsOf(executor, table, alias, sources, joins);
        final String text = relations == null ? null : queryInPlace(target, alias, where, sources);
        final FrostlakeParser.SqlScriptContext parsed = text == null ? null : SyntaxErrorListener.cleanParse(text);
        final FrostlakeParser.SelectStatementContext query = parsed == null ? null : firstQuery(parsed);
        if (query == null || query.selectOperand().size() != 1 || query.selectOperand(0).selectClause() == null) {
            return;
        }
        final CorrelationPlanJudgement judgement = CorrelationPlanJudgement.of(executor, query,
            query.selectOperand(0).selectClause(), table, relations, null);
        final RuntimeException refused = judgement == null ? null : judgement.forDml().refusal();
        if (refused != null) {
            throw refused;
        }
        if (relations.size() > 1) {
            return;
        }
        final long rows = executor.storedRowCount(table);
        final Token nullTested = rows >= 0 && rows <= 1 ? null
            : nullTestedMembership(where, ruleOver(executor, table, alias), true, false);
        if (nullTested != null) {
            throw NullableAntiJoins.placed(nullTested);
        }
    }

    /**
     * The target and the catalog tables a FROM or a USING lists beside it, each by the name the statement gives it, or
     * null where it reads any other source, joins one, or gives two the same name or reads one table twice.
     */
    private static Map<String, Table> relationsOf(final QueryExecutor executor, final Table table,
                                                  final FrostlakeParser.IdentifierContext alias,
                                                  final List<FrostlakeParser.TableReferenceContext> sources,
                                                  final List<FrostlakeParser.JoinClauseContext> joins) {
        final Map<String, Table> relations = new HashMap<>();
        relations.put((alias != null ? ParseTreeText.getIdentifier(alias) : table.getName()).toUpperCase(Locale.ROOT),
            table);
        if (sources == null || sources.isEmpty()) {
            return relations;
        }
        if (joins != null && !joins.isEmpty()) {
            return null;
        }
        for (final FrostlakeParser.TableReferenceContext source : sources) {
            final Table read = CorrelationPlanJudgement.plainTable(source)
                ? executor.statisticsTable(source.tableSource()) : null;
            if (read == null || !read.isCatalogResident() || relations.containsValue(read)) {
                return null;
            }
            final String name = source.aliasName() != null ? ParseTreeText.getIdentifier(source.aliasName())
                : source.nonJoinKeywordIdentifier() != null
                    ? SqlIdentifiers.canonicalText(source.nonJoinKeywordIdentifier().getText()) : read.getName();
            if (relations.put(name.toUpperCase(Locale.ROOT), read) != null) {
                return null;
            }
        }
        return relations;
    }

    /** The FROM list of the query a statement's part is read into: the target and the sources, as written. */
    private static String fromList(final FrostlakeParser.ObjectNameContext target,
                                   final FrostlakeParser.IdentifierContext alias,
                                   final List<FrostlakeParser.TableReferenceContext> sources) {
        final StringBuilder list = new StringBuilder(written(target));
        if (alias != null) {
            list.append(' ').append(written(alias));
        }
        if (sources != null) {
            for (final FrostlakeParser.TableReferenceContext source : sources) {
                list.append(',').append(written(source));
            }
        }
        return list.toString();
    }

    /** The rule judging a subquery against the target's row. */
    private static CorrelatedSubqueryRule ruleOver(final QueryExecutor executor, final Table table,
                                                   final FrostlakeParser.IdentifierContext alias) {
        final String name = (alias != null ? ParseTreeText.getIdentifier(alias) : table.getName())
            .toUpperCase(Locale.ROOT);
        final Set<String> outerNames = new HashSet<>();
        for (final TableColumn column : table.getColumns()) {
            final String upper = column.getName().toUpperCase(Locale.ROOT);
            outerNames.add(upper);
            outerNames.add(name + "." + upper);
        }
        final Map<String, Table> relations = new HashMap<>();
        relations.put(name, table);
        return new CorrelatedSubqueryRule(executor, outerNames, relations, null);
    }

    /**
     * Where the first IN or ANY a node holds is refused for the NULL test its query makes of the target's row, or null:
     * a SET value's wherever it stands, {@code UPDATE t SET b = k IN (SELECT k FROM i WHERE t.k IS NULL)}, and a
     * WHERE's as the operand of an IS NULL, {@code DELETE FROM t WHERE (k IN (…)) IS NULL} (live-verified).
     *
     * @param node      the node
     * @param rule      the rule over the target's row
     * @param underTest true to judge only what an IS [NOT] NULL tests
     * @param tested    whether the node stands under one
     */
    private static Token nullTestedMembership(final ParseTree node, final CorrelatedSubqueryRule rule,
                                              final boolean underTest, final boolean tested) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return null;
        }
        if ((tested || !underTest) && !(node instanceof FrostlakeParser.ExistsExprContext)) {
            final Token at = CorrelationPlanJudgement.nullTestAnchor(rule, node);
            if (at != null) {
                return at;
            }
        }
        final boolean below = tested || node instanceof FrostlakeParser.IsNullExprContext;
        for (int i = 0; i < node.getChildCount(); i++) {
            final Token at = nullTestedMembership(node.getChild(i), rule, underTest, below);
            if (at != null) {
                return at;
            }
        }
        return null;
    }

    /**
     * Refuses an UPDATE for the first anti-join of its SET values the account cannot evaluate (see
     * {@link NullableAntiJoins}): {@code UPDATE t SET b = (k NOT IN (SELECT k FROM i))} over a column holding a NULL
     * is refused at the query's SELECT, whether or not the target holds a row, and so is a keyed one over a query
     * that may answer NULL (see {@link NullableAntiJoins#keyedValueRefusal}) (live-verified).
     *
     * @param executor    the executor
     * @param table       the statement's target
     * @param alias       the target's alias as written, or null
     * @param assignments the SET list
     */
    static void requireAntiJoins(final QueryExecutor executor, final Table table,
                                 final FrostlakeParser.IdentifierContext alias,
                                 final List<FrostlakeParser.AssignmentContext> assignments) {
        final List<ParserRuleContext> values = new ArrayList<>();
        for (final FrostlakeParser.AssignmentContext assignment : assignments) {
            values.add(assignment.booleanExpr());
        }
        final String name = (alias != null ? ParseTreeText.getIdentifier(alias) : table.getName())
            .toUpperCase(Locale.ROOT);
        final Set<String> outerNames = new HashSet<>();
        for (final TableColumn column : table.getColumns()) {
            final String upper = column.getName().toUpperCase(Locale.ROOT);
            outerNames.add(upper);
            outerNames.add(name + "." + upper);
        }
        final Map<String, Table> relations = new HashMap<>();
        relations.put(name, table);
        final NullableAntiJoins judged = new NullableAntiJoins(executor,
            new CorrelatedSubqueryRule(executor, outerNames, relations, null), relations);
        RuntimeException refused = judged.refusal(values);
        if (refused == null) {
            refused = judged.keyedValueRefusal(values);
        }
        if (refused != null) {
            throw refused;
        }
    }

    /**
     * Refuses a DELETE or an UPDATE for the first NOT IN or {@code <> ALL} of its WHERE that the account cannot
     * evaluate over a target of more than one row (see {@link NullableAntiJoins#refusesKeyedInDml}): {@code UPDATE t
     * SET k = -1 WHERE t.id NOT IN (SELECT val FROM i WHERE i.k = t.k)} over a {@code val} holding a NULL is refused
     * at the query's SELECT, with or without a FROM or a USING, where the same filter of a query is answered
     * (live-verified).
     *
     * @param executor the executor
     * @param table    the statement's target
     * @param alias    the target's alias as written, or null
     * @param where    the statement's WHERE, or null
     */
    static void requireKeyedAntiJoins(final QueryExecutor executor, final Table table,
                                      final FrostlakeParser.IdentifierContext alias,
                                      final FrostlakeParser.WhereClauseContext where) {
        if (where == null || !holdsSubquery(where)) {
            return;
        }
        final long rows = executor.storedRowCount(table);
        if (rows >= 0 && rows <= 1) {
            return;   // a target of one row at most is read row by row
        }
        final List<ParserRuleContext> antiJoins = new ArrayList<>();
        NullableAntiJoins.collect(where.booleanExpr(), antiJoins);
        if (antiJoins.isEmpty()) {
            return;
        }
        final String name = (alias != null ? ParseTreeText.getIdentifier(alias) : table.getName())
            .toUpperCase(Locale.ROOT);
        final Set<String> outerNames = new HashSet<>();
        for (final TableColumn column : table.getColumns()) {
            final String upper = column.getName().toUpperCase(Locale.ROOT);
            outerNames.add(upper);
            outerNames.add(name + "." + upper);
        }
        final Map<String, Table> relations = new HashMap<>();
        relations.put(name, table);
        final NullableAntiJoins judged = new NullableAntiJoins(executor,
            new CorrelatedSubqueryRule(executor, outerNames, relations, null), relations);
        if (neverTrue(where.booleanExpr(), judged)) {
            return;   // the WHERE folds to FALSE, and nothing of it is planned
        }
        for (final ParserRuleContext antiJoin : antiJoins) {
            if (judged.refusesKeyedInDml(antiJoin)) {
                throw NullableAntiJoins.placed(NullableAntiJoins.anchor(antiJoin));
            }
        }
    }

    /**
     * Whether a conjunct of the WHERE, through AND and parentheses, is an anti-join no row passes (see
     * {@link NullableAntiJoins#neverTrue}): beside {@code AND t.id NOT IN (SELECT val FROM i)} over a {@code val}
     * holding a NULL, a keyed NOT IN is answered (live-verified).
     */
    private static boolean neverTrue(final FrostlakeParser.BooleanExprContext condition,
                                     final NullableAntiJoins judged) {
        if (condition instanceof FrostlakeParser.AndExprContext) {
            final FrostlakeParser.AndExprContext and = (FrostlakeParser.AndExprContext) condition;
            return neverTrue(and.booleanExpr(0), judged) || neverTrue(and.booleanExpr(1), judged);
        }
        if (!(condition instanceof FrostlakeParser.ValueExprContext)) {
            return false;
        }
        final FrostlakeParser.ExpressionContext value = ((FrostlakeParser.ValueExprContext) condition).expression();
        if (value instanceof FrostlakeParser.ParenExprContext) {
            return neverTrue(((FrostlakeParser.ParenExprContext) value).booleanExpr(), judged);
        }
        return judged.neverTrue(value);
    }

    /**
     * Refuses an UPDATE for the first SET value holding a subquery the account cannot evaluate, a MERGE for an EXISTS:
     * a SET value is judged as the select item of a query over the target, and over an UPDATE's sources, so {@code UPDATE t SET b = NOT EXISTS (SELECT 1
     * FROM i WHERE t.k IS NULL)} over a {@code k} holding NULLs and other values is refused at the EXISTS, as
     * {@code SELECT NOT EXISTS (…) FROM t} is, where the same filter in the WHERE is answered (live-verified).
     *
     * @param executor    the executor
     * @param table       the statement's target
     * @param target      the target's name as written
     * @param alias       the target's alias as written, or null
     * @param assignments the SET list
     * @param where       the statement's WHERE, or null
     * @param sources     the sources its FROM lists
     * @param joins       the joins written after them
     */
    static void requireSetSubqueries(final QueryExecutor executor, final Table table,
                                     final FrostlakeParser.ObjectNameContext target,
                                     final FrostlakeParser.IdentifierContext alias,
                                     final List<FrostlakeParser.AssignmentContext> assignments,
                                     final FrostlakeParser.WhereClauseContext where,
                                     final List<FrostlakeParser.TableReferenceContext> sources,
                                     final List<FrostlakeParser.JoinClauseContext> joins) {
        final Map<String, Table> relations = relationsOf(executor, table, alias, sources, joins);
        final RuntimeException refused = relations == null ? null
            : setExistenceRefusal(executor, table, target, alias, assignments, relations,
                " FROM " + fromList(target, alias, sources) + (where == null ? "" : " " + writtenWhole(where)));
        if (refused != null) {
            throw refused;
        }
    }

    /**
     * The refusal {@link #requireSetSubqueries} raises, or null.
     *
     * @param executor    the executor
     * @param table       the statement's target
     * @param target      the target's name as written
     * @param alias       the target's alias as written, or null
     * @param assignments the SET list
     * @param relations   an UPDATE's relations by the names it gives them, or null for a MERGE, whose EXISTS values
     *                    are judged over the target alone
     * @param from        an UPDATE's FROM and WHERE as a query over the relations writes them, or null for a MERGE
     * @return the refusal of the first SET value refused, or null
     */
    static RuntimeException setExistenceRefusal(final QueryExecutor executor, final Table table,
                                                final FrostlakeParser.ObjectNameContext target,
                                                final FrostlakeParser.IdentifierContext alias,
                                                final List<FrostlakeParser.AssignmentContext> assignments,
                                                final Map<String, Table> relations, final String from) {
        for (final FrostlakeParser.AssignmentContext assignment : assignments) {
            final FrostlakeParser.BooleanExprContext value = assignment.booleanExpr();
            final long rows = executor.storedRowCount(table);
            final Token nullTested = rows >= 0 && rows <= 1 || relations != null && relations.size() > 1 ? null
                : nullTestedMembership(value, ruleOver(executor, table, alias), false, false);
            if (nullTested != null) {
                return NullableAntiJoins.placed(nullTested);
            }
            if (relations == null ? !holdsExists(value) : !holdsSubquery(value)) {
                continue;
            }
            final String opened = inPlace(value, "SELECT");
            final String text = opened == null ? null
                : opened + (from == null ? " FROM " + fromList(target, alias, null) : from);
            final FrostlakeParser.SqlScriptContext parsed =
                text == null ? null : SyntaxErrorListener.cleanParse(text);
            final FrostlakeParser.SelectStatementContext query = parsed == null ? null : firstQuery(parsed);
            if (query == null || query.selectOperand().size() != 1
                    || query.selectOperand(0).selectClause() == null) {
                continue;
            }
            final CorrelationPlanJudgement judgement = CorrelationPlanJudgement.of(executor, query,
                query.selectOperand(0).selectClause(), table,
                relations == null ? relationsOf(executor, table, alias, null, null) : relations, null);
            final RuntimeException refused = judgement == null ? null : judgement.forItems().refusal();
            if (refused != null) {
                return refused;
            }
        }
        return null;
    }

    /** Whether a value holds an EXISTS, outside any query of its own. */
    private static boolean holdsExists(final ParseTree node) {
        if (node instanceof FrostlakeParser.ExistsExprContext) {
            return true;
        }
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsExists(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the WHERE holds a query at all, the only thing the judgement reads. */
    private static boolean holdsSubquery(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsSubquery(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The statement's text up to its WHERE's end, everything before the WHERE blanked but its line breaks and a query
     * over the target written there (see {@link #inPlace}).
     */
    private static String queryInPlace(final FrostlakeParser.ObjectNameContext target,
                                       final FrostlakeParser.IdentifierContext alias,
                                       final FrostlakeParser.WhereClauseContext where,
                                       final List<FrostlakeParser.TableReferenceContext> sources) {
        return inPlace(where, "SELECT*FROM " + fromList(target, alias, sources));
    }

    /**
     * The statement's text up to a node's end, everything before the node blanked but its line breaks and a query's
     * opening written there: into the first stretch of a line that holds it, or, where the lines before the node's
     * are all too short, over the first of them, whose length places nothing in the node.
     *
     * @param node    the node, whose tokens keep their lines and positions
     * @param standIn the query's opening, written on one line
     * @return the text, or null where the node's own line holds all there is before it and is too short
     */
    private static String inPlace(final ParserRuleContext node, final String standIn) {
        final CharStream input = node.getStart().getInputStream();
        final int start = node.getStart().getStartIndex();
        final int stop = node.getStop().getStopIndex();
        if (input == null || start < 0 || stop < start) {
            return null;
        }
        final StringBuilder before = new StringBuilder(start == 0 ? "" : input.getText(Interval.of(0, start - 1)));
        int run = 0;
        int placedAt = -1;
        int firstBreak = -1;
        for (int i = 0; i < before.length(); i++) {
            final char written = before.charAt(i);
            if (written == '\n' || written == '\r') {
                run = 0;
                firstBreak = firstBreak < 0 ? i : firstBreak;
                continue;
            }
            before.setCharAt(i, ' ');
            run++;
            if (placedAt < 0 && run == standIn.length() + 1) {
                placedAt = i - standIn.length();
            }
        }
        if (placedAt >= 0) {
            before.replace(placedAt, placedAt + standIn.length(), standIn);
        } else if (firstBreak >= 0) {
            before.replace(0, firstBreak, standIn);
        } else {
            return null;
        }
        return before + input.getText(Interval.of(start, stop));
    }

    /** A clause as written, over the lines it takes. */
    private static String writtenWhole(final ParserRuleContext node) {
        return node.getStart().getInputStream().getText(
            Interval.of(node.getStart().getStartIndex(), node.getStop().getStopIndex()));
    }

    /** A name as written, on one line. */
    private static String written(final ParserRuleContext node) {
        final String text = node.getStart().getInputStream().getText(
            Interval.of(node.getStart().getStartIndex(), node.getStop().getStopIndex()));
        return text.indexOf('\n') < 0 && text.indexOf('\r') < 0 ? text : node.getText();
    }

    private static FrostlakeParser.SelectStatementContext firstQuery(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return (FrostlakeParser.SelectStatementContext) node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final FrostlakeParser.SelectStatementContext found = firstQuery(node.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }
}
