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

package dev.frostlake.executor.operators;

import dev.frostlake.executor.QueryMemory;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.executor.ValueComparisons;
import dev.frostlake.executor.expressions.BinaryOperator;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Snowflake {@code ASOF JOIN}: for every left row, the single CLOSEST right row that satisfies the
 * {@code MATCH_CONDITION} — the newest right row at or before the left row's timestamp, and the
 * mirror-image for the {@code <} / {@code <=} directions.
 *
 * <p>Live-verified semantics (probed against a real account):
 * <ul>
 *   <li>The result is LEFT OUTER: a left row with no qualifying right row survives, null-extended over
 *       the right table's columns.</li>
 *   <li>{@code >=} / {@code >} pick the right row with the GREATEST match value among those satisfying
 *       the condition; {@code <=} / {@code <} pick the SMALLEST. Those four are the only operators
 *       Snowflake allows in a MATCH_CONDITION.</li>
 *   <li>A NULL on either side of the comparison never matches, so such right rows are skipped.</li>
 *   <li>The optional {@code ON} / {@code USING} equality clause narrows the candidate set per left row
 *       (it partitions the join); without it every right row is a candidate.</li>
 * </ul>
 */
public class AsofJoinOperator implements Operator {
    private static final Logger logger = LoggerFactory.getLogger(AsofJoinOperator.class);

    private final Table leftTable;
    private final Table rightTable;
    private final List<Row> rightRows;
    private final BinaryOperator matchOperator;
    private final Expression leftMatchExpression;
    private final RowExpressionEvaluator leftMatchEvaluator;
    private final Expression rightMatchExpression;
    private final RowExpressionEvaluator rightMatchEvaluator;
    private final JoinConditionEvaluator partitionEvaluator;
    private JoinOperator buckets;

    private static final int KIND_OTHER = 0;
    private static final int KIND_EXACT = 1;
    private static final int KIND_DATE = 2;
    private static final int KIND_MOMENT = 3;

    /**
     * @param leftTable            left input metadata
     * @param rightTable           right input metadata
     * @param rightRows            the right input's rows
     * @param matchOperator        the MATCH_CONDITION comparison ({@code >=}, {@code >}, {@code <=}, {@code <})
     * @param leftMatchExpression  the condition's left operand, evaluated against a LEFT row
     * @param leftMatchEvaluator   evaluator bound to the left input
     * @param rightMatchExpression the condition's right operand, evaluated against a RIGHT row
     * @param rightMatchEvaluator  evaluator bound to the right input
     * @param partitionEvaluator   the ON / USING equality test over a (left, right) pair, or null when absent
     */
    public AsofJoinOperator(final Table leftTable, final Table rightTable, final List<Row> rightRows,
                            final BinaryOperator matchOperator,
                            final Expression leftMatchExpression,
                            final RowExpressionEvaluator leftMatchEvaluator,
                            final Expression rightMatchExpression,
                            final RowExpressionEvaluator rightMatchEvaluator,
                            final JoinConditionEvaluator partitionEvaluator) {
        this.leftTable = leftTable;
        this.rightTable = rightTable;
        this.rightRows = rightRows;
        this.matchOperator = matchOperator;
        this.leftMatchExpression = leftMatchExpression;
        this.leftMatchEvaluator = leftMatchEvaluator;
        this.rightMatchExpression = rightMatchExpression;
        this.rightMatchEvaluator = rightMatchEvaluator;
        this.partitionEvaluator = partitionEvaluator;
    }

    /**
     * Look for a left row's match among the right rows of its ON / USING keys alone.
     *
     * @param keyed a join of the same two sides with those keys set
     */
    public void bucketedBy(final JoinOperator keyed) {
        this.buckets = keyed;
    }

    @Override
    public List<Row> execute(final List<Row> leftRows, final OperatorContext context) {
        logger.debug("Executing ASOF JOIN: {} rows (left) x {} rows (right)",
            leftRows.size(), rightRows.size());
        final int rightWidth = rightTable.columnCount();
        // The right operand depends only on the right row, so evaluate it once per right row.
        final Object[] rightKeys = new Object[rightRows.size()];
        for (int i = 0; i < rightRows.size(); i++) {
            rightKeys[i] = rightMatchEvaluator.evaluate(rightMatchExpression, rightRows.get(i));
        }

        final boolean preferGreater = matchOperator == BinaryOperator.GREATER_THAN
            || matchOperator == BinaryOperator.GREATER_THAN_OR_EQUAL;
        final List<List<Integer>> candidates = buckets == null ? null : buckets.candidates(leftRows);
        final List<Integer> everyRight = new ArrayList<>(rightRows.size());
        for (int i = 0; i < rightRows.size(); i++) {
            everyRight.add(i);
        }
        final Map<List<Integer>, int[]> sorted = new IdentityHashMap<>();

        final List<Row> result = new ArrayList<>(leftRows.size());
        for (int l = 0; l < leftRows.size(); l++) {
            StatementCancellation.check();
            final Row leftRow = leftRows.get(l);
            final Object leftKey = leftMatchEvaluator.evaluate(leftMatchExpression, leftRow);
            final List<Integer> bucket = candidates == null ? everyRight : candidates.get(l);
            Row best = null;
            if (leftKey != null && bucket != null) {
                int[] order = sorted.get(bucket);
                if (order == null) {
                    order = byMatchValue(bucket, rightKeys);
                    sorted.put(bucket, order);
                }
                best = order.length > 0 && kindOf(leftKey) != KIND_OTHER
                        && kindOf(leftKey) == kindOf(rightKeys[order[0]])
                    ? closestOfSorted(leftRow, leftKey, order, rightKeys, preferGreater)
                    : closestOfAll(leftRow, leftKey, bucket, rightKeys, preferGreater);
            }
            final List<Object> combined = new ArrayList<>(leftRow.getValues());
            if (best != null) {
                combined.addAll(best.getValues());
            } else {
                for (int i = 0; i < rightWidth; i++) {
                    combined.add(null);
                }
            }
            result.add(QueryMemory.chargeShared(new Row(combined)));
        }
        return result;
    }

    /**
     * A bucket's rows with a match value from the least value to the greatest, rows of one value in their own order;
     * empty where the values are not all of one kind whose order a search can rely on.
     */
    private static int[] byMatchValue(final List<Integer> bucket, final Object[] rightKeys) {
        final List<Integer> valued = new ArrayList<>(bucket.size());
        int kind = KIND_OTHER;
        for (final Integer index : bucket) {
            final Object key = rightKeys[index];
            if (key == null) {
                continue;
            }
            final int next = kindOf(key);
            if (next == KIND_OTHER || !valued.isEmpty() && next != kind) {
                return new int[0];
            }
            kind = next;
            valued.add(index);
        }
        valued.sort(new Comparator<Integer>() {
            @Override
            public int compare(final Integer one, final Integer other) {
                return ValueComparisons.compareValues(rightKeys[one], rightKeys[other]);
            }
        });
        final int[] order = new int[valued.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = valued.get(i);
        }
        return order;
    }

    /** The kind of a match value: exact numbers, dates and unzoned timestamps each have one order of their own. */
    private static int kindOf(final Object key) {
        if (key instanceof Long || key instanceof Integer || key instanceof BigDecimal) {
            return KIND_EXACT;
        }
        if (key instanceof LocalDate) {
            return KIND_DATE;
        }
        return key instanceof LocalDateTime ? KIND_MOMENT : KIND_OTHER;
    }

    /** The closest right row of a sorted bucket that meets the condition and the ON clause, or null. */
    private Row closestOfSorted(final Row leftRow, final Object leftKey, final int[] order, final Object[] rightKeys,
                                final boolean preferGreater) {
        // The rows that meet the condition are the first ones where it looks back, the last ones where it looks on.
        int low = 0;
        int high = order.length;
        while (low < high) {
            final int middle = (low + high) >>> 1;
            if (satisfies(leftKey, rightKeys[order[middle]]) == preferGreater) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        if (!preferGreater) {
            // Ascending, the rows of one value in their own order.
            for (int i = low; i < order.length; i++) {
                if (joins(leftRow, order[i])) {
                    return rightRows.get(order[i]);
                }
            }
            return null;
        }
        int end = low;
        while (end > 0) {
            // The rows of the greatest value left, the first of them first.
            int start = end - 1;
            while (start > 0 && ValueComparisons.compareValues(rightKeys[order[start - 1]],
                    rightKeys[order[end - 1]]) == 0) {
                start--;
            }
            for (int i = start; i < end; i++) {
                if (joins(leftRow, order[i])) {
                    return rightRows.get(order[i]);
                }
            }
            end = start;
        }
        return null;
    }

    /** The closest right row of a bucket in any order, the first among equals, or null. */
    private Row closestOfAll(final Row leftRow, final Object leftKey, final List<Integer> bucket,
                             final Object[] rightKeys, final boolean preferGreater) {
        Row best = null;
        Object bestKey = null;
        for (final Integer index : bucket) {
            final Object rightKey = rightKeys[index];
            if (rightKey == null || !satisfies(leftKey, rightKey) || !joins(leftRow, index)) {
                continue;
            }
            if (best == null || closer(rightKey, bestKey, preferGreater)) {
                best = rightRows.get(index);
                bestKey = rightKey;
            }
        }
        return best;
    }

    private boolean joins(final Row leftRow, final int index) {
        return partitionEvaluator == null || partitionEvaluator.matches(leftRow, rightRows.get(index));
    }

    /** The MATCH_CONDITION comparison itself, over two non-NULL values. */
    private boolean satisfies(final Object leftKey, final Object rightKey) {
        final int cmp = ValueComparisons.compareValues(leftKey, rightKey);
        switch (matchOperator) {
            case GREATER_THAN:
                return cmp > 0;
            case GREATER_THAN_OR_EQUAL:
                return cmp >= 0;
            case LESS_THAN:
                return cmp < 0;
            case LESS_THAN_OR_EQUAL:
                return cmp <= 0;
            default:
                return false;
        }
    }

    /** True when {@code candidate} is a closer match than the incumbent {@code best}. */
    private boolean closer(final Object candidate, final Object best, final boolean preferGreater) {
        final int cmp = ValueComparisons.compareValues(candidate, best);
        return preferGreater ? cmp > 0 : cmp < 0;
    }

    @Override
    public String getDescription() {
        return String.format(Locale.ROOT, "ASOF JOIN[%s x %s MATCH_CONDITION %s %s %s]",
            leftTable.getName(), rightTable.getName(),
            leftMatchExpression, matchOperator, rightMatchExpression);
    }
}
