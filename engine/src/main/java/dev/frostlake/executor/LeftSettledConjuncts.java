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
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.LiteralType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The conditions of a WHERE that are settled before its rows reach it: those a table function of the FROM clause
 * put before itself (see {@link LateralInputFilter}). Every row such a function hands on has passed them, and so
 * has every row joined from it, so the WHERE that follows reads each of them as the TRUE it is known to be and
 * evaluates, for each joined row, the conditions that are left. The predicate keeps its shape - a condition
 * settled stands in it as TRUE, where it stood - so what the others answer, raise or decide is what they did.
 *
 * <p>A condition is read as settled only where nothing could make it answer otherwise for a joined row: it is one
 * of the predicate's top-level conditions, the function's stage tested its rows in the run whose rows the WHERE now
 * reads, it holds no query, and every bare name in it is a column of one relation of the whole FROM clause, so the
 * WHERE reads it from the relation the filter read it from. Where the predicate handed in is not the WHERE's as it
 * is written, condition for condition, nothing is settled.
 */
final class LeftSettledConjuncts {

    // The conditions this thread's WHERE stages have read as settled, row by row (see readAsSettled).
    private static final ThreadLocal<long[]> READ_AS_SETTLED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final List<LateralInputFilter> filters;
    /** For each filter, the places of its conditions that may be read as settled. */
    private final List<List<Integer>> settleable;
    private final int written;
    /** The places settled for the run at hand, or null when none is. */
    private boolean[] settled;
    private int settledCount;
    /** The predicate last handed in during the run, and what is evaluated in its place. */
    private Expression whole;
    private Expression reduced;
    /** This thread's count of conditions read as settled, held for the run. */
    private long[] counted;

    private LeftSettledConjuncts(final List<LateralInputFilter> filters, final List<List<Integer>> settleable,
                                 final int written) {
        this.filters = filters;
        this.settleable = settleable;
        this.written = written;
    }

    /**
     * The settled conditions of a WHERE, when a table function of its FROM clause put some before itself.
     *
     * @param executor  the executor planning the WHERE
     * @param relations the FROM clause's relations, as the WHERE reads them
     * @param allTables the same, in combined-row order
     * @param select    the select clause, or null
     * @param predicate the text the stage filters by
     * @return the conditions, or null where the stage filters by anything but the WHERE as written or none of its
     *         conditions can be read as settled
     */
    static LeftSettledConjuncts of(final QueryExecutor executor, final Map<String, Table> relations,
                                   final List<Table> allTables, final FrostlakeParser.SelectClauseContext select,
                                   final String predicate) {
        if (!(relations instanceof FromClauseRelations) || ((FromClauseRelations) relations).leftFilters().isEmpty()
                || select == null || select.whereClause() == null || select.whereClause().booleanExpr() == null
                || allTables == null || predicate == null
                || !predicate.equals(executor.getOriginalText(select.whereClause().booleanExpr()))) {
            return null;
        }
        final List<LateralInputFilter> filters = new ArrayList<>();
        final List<List<Integer>> settleable = new ArrayList<>();
        int written = -1;
        for (final LateralInputFilter filter : ((FromClauseRelations) relations).leftFilters()) {
            final List<Integer> places = new ArrayList<>();
            for (int i = 0; i < filter.taken().size(); i++) {
                if (readsOneRelationEach(filter.taken().get(i), allTables)) {
                    places.add(filter.places().get(i));
                }
            }
            if (written >= 0 && written != filter.written()) {
                return null;
            }
            written = filter.written();
            if (!places.isEmpty()) {
                filters.add(filter);
                settleable.add(places);
            }
        }
        return filters.isEmpty() ? null : new LeftSettledConjuncts(filters, settleable, written);
    }

    /** Whether a condition holds no query and every bare name in it is a column of exactly one relation. */
    private static boolean readsOneRelationEach(final ParseTree node, final List<Table> allTables) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            if (parts.length == 1) {
                int carrying = 0;
                for (final Table relation : allTables) {
                    if (relation != null && relation.hasColumn(parts[0])) {
                        carrying++;
                    }
                }
                return carrying == 1;
            }
            return parts.length == 2;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!readsOneRelationEach(node.getChild(i), allTables)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Starts a run of the WHERE stage: the conditions of each filter whose stage has tested its rows since the
     * WHERE last ran are settled for this run's rows.
     */
    void begin() {
        settled = null;
        settledCount = 0;
        whole = null;
        reduced = null;
        counted = READ_AS_SETTLED.get();
        for (int f = 0; f < filters.size(); f++) {
            if (!filters.get(f).tookRun()) {
                continue;
            }
            if (settled == null) {
                settled = new boolean[written];
            }
            for (final Integer place : settleable.get(f)) {
                if (!settled[place.intValue()]) {
                    settled[place.intValue()] = true;
                    settledCount++;
                }
            }
        }
    }

    /**
     * What is evaluated for a row in place of the predicate.
     *
     * @param predicate the predicate the WHERE evaluates for the row
     * @return the predicate with each settled condition standing as TRUE, or the predicate itself
     */
    Expression of(final Expression predicate) {
        if (settled == null) {
            return predicate;
        }
        if (predicate != whole) {
            whole = predicate;
            final List<Expression> conditions = new ArrayList<>();
            collect(predicate, conditions);
            reduced = conditions.size() == written ? rebuilt(predicate, new int[1]) : predicate;
        }
        if (reduced != predicate) {
            counted[0] += settledCount;
        }
        return reduced;
    }

    /** The top-level AND operands of a predicate, in order; a conjunction written in parentheses is one. */
    private static void collect(final Expression predicate, final List<Expression> conditions) {
        if (isOpenConjunction(predicate)) {
            collect(((BinaryOperationExpression) predicate).getLeft(), conditions);
            collect(((BinaryOperationExpression) predicate).getRight(), conditions);
            return;
        }
        conditions.add(predicate);
    }

    private static boolean isOpenConjunction(final Expression predicate) {
        return predicate != null && predicate.getClass() == BinaryOperationExpression.class
            && ((BinaryOperationExpression) predicate).getOperator() == BinaryOperator.AND
            && !((BinaryOperationExpression) predicate).isWrittenInParentheses();
    }

    /** The same conjunction over the same conditions, a settled one replaced by TRUE; {@code next} counts places. */
    private Expression rebuilt(final Expression predicate, final int[] next) {
        if (isOpenConjunction(predicate)) {
            final BinaryOperationExpression conjunction = (BinaryOperationExpression) predicate;
            final Expression left = rebuilt(conjunction.getLeft(), next);
            final Expression right = rebuilt(conjunction.getRight(), next);
            if (left == conjunction.getLeft() && right == conjunction.getRight()) {
                return conjunction;
            }
            final BinaryOperationExpression copy = new BinaryOperationExpression(left, BinaryOperator.AND, right);
            copy.setPosition(conjunction.getPosition());
            return copy;
        }
        return settled[next[0]++] ? new LiteralExpression(Boolean.TRUE, LiteralType.BOOLEAN) : predicate;
    }

    /**
     * How many conditions this thread's WHERE stages have read as settled so far, a row at a time: for each row a
     * stage tested, the conditions it did not evaluate. The difference between two readings is the number between
     * them.
     *
     * @return the count
     */
    static long readAsSettled() {
        return READ_AS_SETTLED.get()[0];
    }
}
