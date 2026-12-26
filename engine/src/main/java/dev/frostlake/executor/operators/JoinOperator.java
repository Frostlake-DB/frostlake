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

import dev.frostlake.executor.DeferredFault;
import dev.frostlake.executor.QueryMemory;
import dev.frostlake.executor.SessionZone;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.executor.ValueComparisons;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.values.JavaDoubleText;
import dev.frostlake.values.VariantValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * JOIN operator - joins two sets of rows based on a condition.
 *
 * This operator supports multiple join types:
 * - INNER JOIN: Returns rows when there's a match in both tables
 * - LEFT JOIN: Returns all rows from left table, matched rows from right
 * - RIGHT JOIN: Returns all rows from right table, matched rows from left
 * - FULL JOIN: Returns all rows when there's a match in either table
 * - CROSS JOIN: Returns Cartesian product of both tables
 */
public class JoinOperator implements Operator {
    private static final Logger logger = LoggerFactory.getLogger(JoinOperator.class);
    /** What a key of the index takes, about: its entry and the list of its rows' positions. */
    private static final int KEY_BYTES = 120;

    private final Table leftTable;
    private final Table rightTable;
    private final RowsProvider rightSide;
    private List<Row> rightRows;
    private final JoinType joinType;
    private final String joinCondition;
    private final JoinConditionEvaluator conditionEvaluator;
    // Equi-join key column indices (left-table-relative, right-table-relative). When set, the join
    // hash-partitions the right side by these keys and probes per left row, re-confirming each
    // candidate pair with conditionEvaluator. Null => nested-loop.
    private int[] leftKeyIdx;
    private int[] rightKeyIdx;
    // Per key position, the expression that computes it for each side, or null where the key is a column.
    private JoinSideKey[] leftKeyReaders;
    private JoinSideKey[] rightKeyReaders;
    // Per key position, how each side's column is read into its bucket where the two columns are of different
    // kinds (see JoinKeyReading); null where every key buckets as carried.
    private JoinKeyReading[] leftKeyReadings;
    private JoinKeyReading[] rightKeyReadings;
    // What pairs the rows of a condition ARRAY_CONTAINS leads, where no equality does; null for none.
    private ArrayMemberKey memberKey;
    private static final Object NULL_KEY = new Object();
    // The pairs of rows this thread's joins have compared so far (see pairsCompared).
    private static final ThreadLocal<long[]> PAIRS_COMPARED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };
    // The kinds of value a computed key position may hold (see computedKeysCompareAlike).
    private static final int KIND_NONE = 0;
    private static final int KIND_MIXED = -1;
    private static final int KIND_NUMBER = 1;
    private static final int KIND_TEXT = 2;
    private static final int KIND_BOOLEAN = 3;
    private static final int KIND_MOMENT = 4;
    private static final int KIND_TIME = 5;
    private static final int KIND_VARIANT = 6;

    /**
     * Create a JOIN operator with a condition evaluator.
     *
     * @param leftTable Left table metadata
     * @param rightTable Right table metadata
     * @param rightRows Rows from the right table
     * @param joinType Type of join to perform
     * @param joinCondition Join condition expression (null for CROSS JOIN)
     * @param conditionEvaluator Evaluator to evaluate join condition on pair of rows (null for CROSS JOIN)
     */
    public JoinOperator(final Table leftTable, final Table rightTable, final List<Row> rightRows,
                       final JoinType joinType, final String joinCondition,
                       final JoinConditionEvaluator conditionEvaluator) {
        this.leftTable = leftTable;
        this.rightTable = rightTable;
        this.rightSide = RowsProvider.of(rightRows);
        this.joinType = joinType;
        this.joinCondition = joinCondition;
        this.conditionEvaluator = conditionEvaluator;
    }

    /**
     * Create a CROSS JOIN operator (no condition).
     */
    /**
     * A join whose right side is read when the join runs — a relation planned as a pipeline of its own.
     *
     * @param leftTable          the left relation
     * @param rightTable         the right relation's shape
     * @param rightSide          the right relation's rows, read when the join runs
     * @param joinType           the join type
     * @param joinCondition      the condition's text, or null
     * @param conditionEvaluator the condition, or null for a cross join
     */
    public JoinOperator(final Table leftTable, final Table rightTable, final RowsProvider rightSide,
                        final JoinType joinType, final String joinCondition,
                        final JoinConditionEvaluator conditionEvaluator) {
        this.leftTable = leftTable;
        this.rightTable = rightTable;
        this.rightSide = rightSide;
        this.joinType = joinType;
        this.joinCondition = joinCondition;
        this.conditionEvaluator = conditionEvaluator;
    }

    public static JoinOperator cross(final Table leftTable, final Table rightTable, final List<Row> rightRows) {
        return new JoinOperator(leftTable, rightTable, rightRows, JoinType.CROSS, null, null);
    }

    /** A cross join whose right side is read when the join runs. */
    public static JoinOperator cross(final Table leftTable, final Table rightTable, final RowsProvider rightSide) {
        return new JoinOperator(leftTable, rightTable, rightSide, JoinType.CROSS, null, null);
    }

    /** Enable hash-join candidate filtering using the given equi-join key column indices. */
    public JoinOperator withEquiKeys(final int[] leftKeyIdx, final int[] rightKeyIdx) {
        this.leftKeyIdx = leftKeyIdx;
        this.rightKeyIdx = rightKeyIdx;
        return this;
    }

    /**
     * Compute some of the keys {@link #withEquiKeys} sets up from an expression of each side rather than from a
     * column: the positions whose reader is not null ignore their column index.
     *
     * @param leftReaders  per key position, the left side's expression or null
     * @param rightReaders per key position, the right side's expression or null
     * @return this operator
     */
    public JoinOperator withKeyExpressions(final JoinSideKey[] leftReaders, final JoinSideKey[] rightReaders) {
        this.leftKeyReaders = leftReaders;
        this.rightKeyReaders = rightReaders;
        return this;
    }

    /**
     * Read some of the keys {@link #withEquiKeys} sets up as an equality between columns of different kinds compares
     * them (see {@link JoinKeyReading}). A value the buckets cannot stand for leaves every pair to the condition.
     *
     * @param leftReadings  per key position, how the left column is read
     * @param rightReadings per key position, how the right column is read
     * @return this operator
     */
    public JoinOperator withKeyReadings(final JoinKeyReading[] leftReadings, final JoinKeyReading[] rightReadings) {
        this.leftKeyReadings = leftReadings;
        this.rightKeyReadings = rightReadings;
        return this;
    }

    /**
     * Propose the pairs of a condition that {@code ARRAY_CONTAINS} leads - the join's own, or for a comma join the
     * WHERE that is applied to what it answers - by the members the two sides hold.
     *
     * @param key the key
     * @return this operator
     */
    public JoinOperator withMemberKey(final ArrayMemberKey key) {
        this.memberKey = key;
        return this;
    }

    /**
     * How many pairs of rows the joins run by this thread have compared so far: every pair of a join that judges
     * each left row against each right row by its condition, and every pair a keyed join draws from a bucket. A
     * keyed join's count grows with its matches, the other's with the product of its two sides.
     *
     * @return the count
     */
    public static long pairsCompared() {
        return PAIRS_COMPARED.get()[0];
    }

    @Override
    public List<Row> execute(final List<Row> leftRows, final OperatorContext context) {
        rightRows = rightSide.rows();
        logger.debug("Executing {} JOIN: {} rows (left) x {} rows (right)",
            joinType, leftRows.size(), rightRows.size());

        if (joinType == JoinType.CROSS || (joinCondition == null && conditionEvaluator == null)) {
            // A comma join whose equality was pushed down from WHERE arrives here WITH keys and
            // WITHOUT a condition: the keys ARE the condition, so the hash path applies and the
            // cartesian product is never built.
            if (leftKeyIdx != null && rightKeyIdx != null) {
                return executeHashJoin(leftRows);
            }
            if (memberKey != null && !leftRows.isEmpty() && !rightRows.isEmpty()) {
                // The WHERE the key was read from judges every pair proposed, and the first one in any case: what it
                // is refused for whatever the rows hold is raised there.
                final List<List<Integer>> candidates = memberKey.candidates(leftRows, rightRows);
                if (candidates != null) {
                    candidates.set(0, withFirst(candidates.get(0)));
                    return executeCandidateJoin(leftRows, candidates);
                }
            }
            return executeCrossJoin(leftRows);
        }

        if (leftKeyIdx != null && rightKeyIdx != null) {
            return executeHashJoin(leftRows);
        }

        if (memberKey != null && !leftRows.isEmpty() && !rightRows.isEmpty()) {
            // What the condition is refused for whatever the rows hold is raised by the first pair, a candidate or not.
            evaluateCondition(leftRows.get(0), rightRows.get(0));
            final List<List<Integer>> candidates = memberKey.candidates(leftRows, rightRows);
            if (candidates != null) {
                return executeCandidateJoin(leftRows, candidates);
            }
        }
        return executeConditionalJoin(leftRows);
    }

    @Override
    public String getDescription() {
        // A USING or NATURAL join matches by key through its evaluator and carries no condition text.
        final String rightSideRead = rightSide.describe() == null ? "" : "{" + rightSide.describe() + "}";
        if (joinType == JoinType.CROSS || joinCondition == null) {
            return String.format(Locale.ROOT, "%s JOIN[%s x %s%s]%s",
                joinType, leftTable.getName(), rightTable.getName(), keysRead(), rightSideRead);
        }

        final String conditionPreview = joinCondition.length() > 30
            ? joinCondition.substring(0, 27) + "..."
            : joinCondition;

        return String.format(Locale.ROOT, "%s JOIN[%s x %s ON %s%s]%s",
            joinType, leftTable.getName(), rightTable.getName(), conditionPreview, keysRead(), rightSideRead);
    }

    /** The columns the hash path buckets the two sides by, as {@code " | HASH L=R, …"}; nothing without keys. */
    private String keysRead() {
        if (leftKeyIdx == null || rightKeyIdx == null) {
            return memberKey == null ? "" : " | HASH " + memberKey.describe();
        }
        final StringBuilder keys = new StringBuilder(" | HASH ");
        for (int i = 0; i < leftKeyIdx.length; i++) {
            keys.append(i > 0 ? ", " : "").append(keyName(leftTable, leftKeyIdx, leftKeyReaders, i)).append('=')
                .append(keyName(rightTable, rightKeyIdx, rightKeyReaders, i));
        }
        return keys.toString();
    }

    private static String keyName(final Table table, final int[] keyIdx, final JoinSideKey[] readers, final int i) {
        if (readers != null && readers[i] != null) {
            return readers[i].describe();
        }
        return columnName(table, keyIdx[i]);
    }

    private static String columnName(final Table table, final int index) {
        return index >= 0 && index < table.columnCount() ? table.columnAt(index).getName() : "$" + (index + 1);
    }

    /**
     * Execute CROSS JOIN - Cartesian product of left and right rows.
     */
    private List<Row> executeCrossJoin(final List<Row> leftRows) {
        final List<Row> resultRows = new ArrayList<>();

        for (final Row leftRow : leftRows) {
            // Each outer row is where the statement's timeout or cancel ends a join.
            StatementCancellation.check();
            for (final Row rightRow : rightRows) {
                final Row combinedRow = combineRows(leftRow, rightRow);
                resultRows.add(QueryMemory.chargeShared(combinedRow));
            }
        }

        logger.debug("CROSS JOIN: {} x {} -> {} rows",
            leftRows.size(), rightRows.size(), resultRows.size());

        return resultRows;
    }

    /**
     * Execute conditional JOIN (INNER, LEFT, RIGHT, FULL).
     */
    private List<Row> executeConditionalJoin(final List<Row> leftRows) {
        final List<Row> resultRows = new ArrayList<>();
        final Set<Integer> matchedRightRows = new HashSet<>();
        PAIRS_COMPARED.get()[0] += (long) leftRows.size() * rightRows.size();

        // Process each left row
        for (final Row leftRow : leftRows) {
            // Each outer row is where the statement's timeout or cancel ends a join.
            StatementCancellation.check();
            boolean leftMatchFound = false;

            // Try to match with each right row
            for (int rightIdx = 0; rightIdx < rightRows.size(); rightIdx++) {
                final Row rightRow = rightRows.get(rightIdx);

                // Evaluate join condition
                final boolean matches = evaluateCondition(leftRow, rightRow);

                if (matches) {
                    resultRows.add(QueryMemory.chargeShared(combineRows(leftRow, rightRow)));
                    leftMatchFound = true;
                    matchedRightRows.add(rightIdx);
                }
            }

            // Handle LEFT JOIN or FULL JOIN - include left row even if no match
            if (!leftMatchFound && (joinType == JoinType.LEFT || joinType == JoinType.FULL)) {
                resultRows.add(QueryMemory.chargeShared(combineRowsWithNullRight(leftRow)));
            }
        }

        // Handle RIGHT JOIN or FULL JOIN - include unmatched right rows
        if (joinType == JoinType.RIGHT || joinType == JoinType.FULL) {
            for (int rightIdx = 0; rightIdx < rightRows.size(); rightIdx++) {
                if (!matchedRightRows.contains(rightIdx)) {
                    resultRows.add(QueryMemory.chargeShared(combineRowsWithNullLeft(rightRows.get(rightIdx))));
                }
            }
        }

        logger.debug("{} JOIN: {} rows (left) x {} rows (right) -> {} rows",
            joinType, leftRows.size(), rightRows.size(), resultRows.size());

        return resultRows;
    }

    /** Candidates with the first right row among them. */
    private static List<Integer> withFirst(final List<Integer> candidates) {
        if (!candidates.isEmpty() && candidates.get(0).intValue() == 0) {
            return candidates;
        }
        final List<Integer> with = new ArrayList<>(candidates.size() + 1);
        with.add(Integer.valueOf(0));
        with.addAll(candidates);
        return with;
    }

    /**
     * As {@link #executeConditionalJoin}, judging for each left row the right rows proposed for it alone.
     *
     * @param candidates per left row the right rows it may join, in their order
     */
    private List<Row> executeCandidateJoin(final List<Row> leftRows, final List<List<Integer>> candidates) {
        final List<Row> resultRows = new ArrayList<>();
        final boolean[] matchedRight = new boolean[rightRows.size()];
        long compared = 0;
        for (int l = 0; l < leftRows.size(); l++) {
            final Row leftRow = leftRows.get(l);
            StatementCancellation.check();
            boolean leftMatchFound = false;
            compared += candidates.get(l).size();
            for (final int idx : candidates.get(l)) {
                final Row rightRow = rightRows.get(idx);
                if (matchesBeyondKeys(leftRow, rightRow)) {
                    resultRows.add(QueryMemory.chargeShared(combineRows(leftRow, rightRow)));
                    leftMatchFound = true;
                    matchedRight[idx] = true;
                }
            }
            if (!leftMatchFound && (joinType == JoinType.LEFT || joinType == JoinType.FULL)) {
                resultRows.add(QueryMemory.chargeShared(combineRowsWithNullRight(leftRow)));
            }
        }
        if (joinType == JoinType.RIGHT || joinType == JoinType.FULL) {
            for (int rightIdx = 0; rightIdx < rightRows.size(); rightIdx++) {
                if (!matchedRight[rightIdx]) {
                    resultRows.add(QueryMemory.chargeShared(combineRowsWithNullLeft(rightRows.get(rightIdx))));
                }
            }
        }
        PAIRS_COMPARED.get()[0] += compared;
        logger.debug("{} MEMBER JOIN: {} (left) x {} (right) -> {} rows",
            joinType, leftRows.size(), rightRows.size(), resultRows.size());
        return resultRows;
    }

    /**
     * Hash join for equi-join conditions: partition the right rows by their join-key value(s), then
     * probe per left row. The extracted keys are a CANDIDATE FILTER only — every candidate pair is
     * still re-confirmed with the full condition evaluator, so results match the nested-loop path
     * regardless of key normalization. Handles all join types like {@link #executeConditionalJoin}.
     */
    private List<Row> executeHashJoin(final List<Row> leftRows) {
        final List<List<Object>> rightKeys = computedKeys(rightRows, rightKeyIdx, rightKeyReaders);
        final List<List<Object>> leftKeys = rightKeys == null ? null
            : computedKeys(leftRows, leftKeyIdx, leftKeyReaders);
        if (rightKeys == null || leftKeys == null || !computedKeysCompareAlike(leftKeys, rightKeys)
                || !readAsCompared(rightKeys, rightKeyReadings) || !readAsCompared(leftKeys, leftKeyReadings)) {
            // A computed key that cannot be read for every row, or whose two sides do not bucket alike, leaves
            // every pair to the condition, as though no key had been found; so does a column of another kind than
            // the one it is compared with, holding a value the buckets cannot stand for.
            if (joinCondition == null && conditionEvaluator == null) {
                return executeCrossJoin(leftRows);
            }
            return executeConditionalJoin(leftRows);
        }
        // A one-row relation with no FROM folds into an inner join's condition, whose = then judges two VARIANTs
        // alone; an outer join keeps its keys (live-verified).
        final boolean folded = joinType != JoinType.LEFT && joinType != JoinType.RIGHT && joinType != JoinType.FULL
            && (leftTable.getFromlessItems() != null || rightTable.getFromlessItems() != null);
        final List<List<Object>> rightVariantKeys = folded ? null : variantKeysOf(rightKeys);
        final List<List<Object>> leftVariantKeys = rightVariantKeys == null ? null : variantKeysOf(leftKeys);
        normalizeKeys(rightKeys, rightKeyReadings);
        normalizeKeys(leftKeys, leftKeyReadings);
        QueryMemory.gatherBytes((long) KEY_BYTES / 2 * (leftKeys.size() + rightKeys.size()));
        final Map<List<Object>, List<Integer>> rightIndex = indexed(rightKeys);

        final List<Row> resultRows = new ArrayList<>();
        final boolean[] matchedRight = new boolean[rightRows.size()];
        long compared = 0;

        for (int l = 0; l < leftRows.size(); l++) {
            final Row leftRow = leftRows.get(l);
            // Each outer row is where the statement's timeout or cancel ends a join.
            StatementCancellation.check();
            boolean leftMatchFound = false;
            final List<Integer> candidates = rightIndex.get(leftKeys.get(l));
            if (candidates != null) {
                compared += candidates.size();
                for (final int idx : candidates) {
                    final Row rightRow = rightRows.get(idx);
                    if ((leftVariantKeys == null || variantKeysAgree(leftVariantKeys.get(l), rightVariantKeys.get(idx)))
                            && matchesBeyondKeys(leftRow, rightRow)) {
                        resultRows.add(QueryMemory.chargeShared(combineRows(leftRow, rightRow)));
                        leftMatchFound = true;
                        matchedRight[idx] = true;
                    }
                }
            }
            if (!leftMatchFound && (joinType == JoinType.LEFT || joinType == JoinType.FULL)) {
                resultRows.add(QueryMemory.chargeShared(combineRowsWithNullRight(leftRow)));
            }
        }

        if (joinType == JoinType.RIGHT || joinType == JoinType.FULL) {
            for (int rightIdx = 0; rightIdx < rightRows.size(); rightIdx++) {
                if (!matchedRight[rightIdx]) {
                    resultRows.add(QueryMemory.chargeShared(combineRowsWithNullLeft(rightRows.get(rightIdx))));
                }
            }
        }

        PAIRS_COMPARED.get()[0] += compared;
        logger.debug("{} HASH JOIN: {} (left) x {} (right) -> {} rows",
            joinType, leftRows.size(), rightRows.size(), resultRows.size());
        return resultRows;
    }

    /**
     * The right rows each left row may join by the keys alone, as positions in their own order: left rows of one key
     * share one list, and one whose key no right row has gets null. The condition still judges every pair.
     *
     * @param leftRows the left rows
     * @return per left row its candidates, or null where the keys leave every pair to the condition
     */
    List<List<Integer>> candidates(final List<Row> leftRows) {
        rightRows = rightSide.rows();
        final List<List<Object>> rightKeys = computedKeys(rightRows, rightKeyIdx, rightKeyReaders);
        final List<List<Object>> leftKeys = rightKeys == null ? null
            : computedKeys(leftRows, leftKeyIdx, leftKeyReaders);
        if (rightKeys == null || leftKeys == null || !computedKeysCompareAlike(leftKeys, rightKeys)
                || !readAsCompared(rightKeys, rightKeyReadings) || !readAsCompared(leftKeys, leftKeyReadings)
                || variantKeysOf(rightKeys) != null && variantKeysOf(leftKeys) != null) {
            return null;
        }
        normalizeKeys(rightKeys, rightKeyReadings);
        normalizeKeys(leftKeys, leftKeyReadings);
        QueryMemory.gatherBytes((long) KEY_BYTES / 2 * (leftKeys.size() + rightKeys.size()));
        final Map<List<Object>, List<Integer>> rightIndex = indexed(rightKeys);
        final List<List<Integer>> candidates = new ArrayList<>(leftRows.size());
        for (final List<Object> key : leftKeys) {
            candidates.add(rightIndex.get(key));
        }
        return candidates;
    }

    /** The positions of the rows of each key, in their own order. */
    private static Map<List<Object>, List<Integer>> indexed(final List<List<Object>> keys) {
        final Map<List<Object>, List<Integer>> index = new HashMap<>();
        for (int r = 0; r < keys.size(); r++) {
            List<Integer> bucket = index.get(keys.get(r));
            if (bucket == null) {
                bucket = new ArrayList<>();
                index.put(keys.get(r), bucket);
                QueryMemory.gatherBytes(KEY_BYTES);
            }
            bucket.add(r);
        }
        return index;
    }

    /**
     * Every row's key, or null when a computed key cannot be read for some row: its refusal, if the pair it belongs
     * to is ever judged, is then the condition's to raise.
     */
    private static List<List<Object>> computedKeys(final List<Row> rows, final int[] keyIdx,
                                                   final JoinSideKey[] readers) {
        final List<List<Object>> keys = new ArrayList<>(rows.size());
        if (readers == null) {
            for (final Row row : rows) {
                keys.add(buildKey(row, keyIdx, null));
            }
            return keys;
        }
        try {
            for (final Row row : rows) {
                keys.add(buildKey(row, keyIdx, readers));
            }
        } catch (final RuntimeException notComputable) {
            return null;
        }
        return keys;
    }

    /**
     * Whether every computed key position holds values of one kind on both sides, so the buckets part no pair the
     * condition would keep: numbers beside numbers, texts beside texts, dates and timestamps beside each other, and
     * so on. Texts beside numbers do too where every text is written in plain digits, and are read here as the
     * numbers they spell; any other text beside a number, or a VARIANT beside anything else, is converted by the
     * comparison and is left to it, as is a value of a kind the buckets do not know.
     */
    private boolean computedKeysCompareAlike(final List<List<Object>> leftKeys, final List<List<Object>> rightKeys) {
        if (leftKeyReaders == null && rightKeyReaders == null) {
            return true;
        }
        for (int i = 0; i < leftKeyIdx.length; i++) {
            final boolean computed = leftKeyReaders != null && leftKeyReaders[i] != null
                || rightKeyReaders != null && rightKeyReaders[i] != null;
            if (!computed) {
                continue;
            }
            final int leftKind = kindAt(leftKeys, i);
            final int rightKind = kindAt(rightKeys, i);
            if (leftKind == KIND_MIXED || rightKind == KIND_MIXED) {
                return false;
            }
            if (leftKind == rightKind || leftKind == KIND_NONE || rightKind == KIND_NONE) {
                continue;
            }
            if (!(leftKind == KIND_TEXT && rightKind == KIND_NUMBER && readAsNumbers(leftKeys, i)
                    || leftKind == KIND_NUMBER && rightKind == KIND_TEXT && readAsNumbers(rightKeys, i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Every row's raw key, copied before the keys are bucketed, when some key value is a VARIANT; otherwise null. A
     * VARIANT key meets another VARIANT key only when the two key alike (see {@link #variantKeysAgree}).
     */
    private static List<List<Object>> variantKeysOf(final List<List<Object>> keys) {
        boolean anyVariant = false;
        for (final List<Object> key : keys) {
            for (final Object value : key) {
                if (value instanceof VariantValue) {
                    anyVariant = true;
                    break;
                }
            }
            if (anyVariant) {
                break;
            }
        }
        if (!anyVariant) {
            return null;
        }
        final List<List<Object>> copies = new ArrayList<>(keys.size());
        for (final List<Object> key : keys) {
            copies.add(new ArrayList<>(key));
        }
        return copies;
    }

    /**
     * Whether two raw keys agree where both sides hold a VARIANT: an equi-join keys two VARIANTs as DISTINCT does,
     * number by exact value, so an integer never meets the double it rounds to there although {@code =} finds the
     * pair equal (live-verified). Other positions are the condition's to judge.
     */
    private static boolean variantKeysAgree(final List<Object> left, final List<Object> right) {
        for (int i = 0; i < left.size(); i++) {
            final Object one = left.get(i);
            final Object other = right.get(i);
            if (one instanceof VariantValue && other instanceof VariantValue
                    && !ValueComparisons.canonicalGroupKeyValue(one).equals(ValueComparisons.canonicalGroupKeyValue(other))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Replaces the value of every key position read as its comparison compares it (see {@link JoinKeyReading}) by
     * the bucket it falls in.
     *
     * @param keys     every row's key, as read
     * @param readings per key position how it is read, or null where every position buckets as carried
     * @return false when some value cannot be bucketed, so the keys must not part any pair
     */
    private static boolean readAsCompared(final List<List<Object>> keys, final JoinKeyReading[] readings) {
        if (readings == null) {
            return true;
        }
        for (int i = 0; i < readings.length; i++) {
            if (readings[i] == JoinKeyReading.AS_CARRIED) {
                continue;
            }
            for (final List<Object> key : keys) {
                final Object bucket = MixedJoinKeys.bucket(readings[i], key.get(i));
                if (bucket == MixedJoinKeys.NOT_BUCKETED) {
                    return false;
                }
                key.set(i, bucket);
            }
        }
        return true;
    }

    /** Replaces every key value by the bucket it falls in; one {@link #readAsCompared} placed in its bucket stays. */
    private static void normalizeKeys(final List<List<Object>> keys, final JoinKeyReading[] readings) {
        for (final List<Object> key : keys) {
            for (int i = 0; i < key.size(); i++) {
                final Object value = key.get(i);
                if (readings != null && readings[i] != JoinKeyReading.AS_CARRIED) {
                    key.set(i, value == null ? NULL_KEY : value);
                } else {
                    key.set(i, normalizeKey(value));
                }
            }
        }
    }

    /** The one kind of value a key position holds over the rows of one side, NULLs aside. */
    private static int kindAt(final List<List<Object>> keys, final int position) {
        int kind = KIND_NONE;
        for (final List<Object> key : keys) {
            kind = joinKind(kind, key.get(position));
        }
        return kind;
    }

    /** Replaces every text at a key position by the number it spells; false, with nothing replaced, where one does not. */
    private static boolean readAsNumbers(final List<List<Object>> keys, final int position) {
        final List<Object> numbers = new ArrayList<>(keys.size());
        for (final List<Object> key : keys) {
            final Object number = MixedJoinKeys.bucket(JoinKeyReading.TEXT_BESIDE_NUMBER, key.get(position));
            if (number == MixedJoinKeys.NOT_BUCKETED) {
                return false;
            }
            numbers.add(number);
        }
        for (int i = 0; i < numbers.size(); i++) {
            keys.get(i).set(position, numbers.get(i));
        }
        return true;
    }

    /** The kind a key position holds so far, given one more of its raw values. */
    private static int joinKind(final int kind, final Object raw) {
        if (raw == null || kind == KIND_MIXED) {
            return kind;
        }
        final int next = kindOf(raw);
        if (next == KIND_MIXED || kind != KIND_NONE && kind != next) {
            return KIND_MIXED;
        }
        return next;
    }

    private static int kindOf(final Object raw) {
        if (raw instanceof VariantValue) {
            return KIND_VARIANT;
        }
        if (raw instanceof Number) {
            return KIND_NUMBER;
        }
        if (raw instanceof String) {
            return KIND_TEXT;
        }
        if (raw instanceof Boolean) {
            return KIND_BOOLEAN;
        }
        if (raw instanceof LocalDate || raw instanceof LocalDateTime || raw instanceof OffsetDateTime
                || raw instanceof ZonedDateTime) {
            return KIND_MOMENT;
        }
        if (raw instanceof LocalTime) {
            return KIND_TIME;
        }
        return KIND_MIXED;
    }

    /** One row's key, its values as read: {@link #normalizeKeys} buckets them once their kinds are known. */
    private static List<Object> buildKey(final Row row, final int[] keyIdx, final JoinSideKey[] readers) {
        final List<Object> key = new ArrayList<>(keyIdx.length);
        for (int i = 0; i < keyIdx.length; i++) {
            if (readers != null && readers[i] != null) {
                key.add(readers[i].read(row));
            } else {
                // Joining reads each key, so a cell a relation deferred raises its fault here.
                key.add(DeferredFault.read(row.getValue(keyIdx[i])));
            }
        }
        return key;
    }

    /**
     * The bucket a key value falls in: values {@code =} finds equal always share one (see {@link #normalizeKey}).
     *
     * @param value the value
     * @return the bucket
     */
    public static Object bucketValue(final Object value) {
        return normalizeKey(value);
    }

    /**
     * Normalize a key value so values the condition treats as equal share a bucket (case-insensitive
     * strings, cross-type numerics). False collisions are harmless — the full condition is re-checked.
     */
    private static Object normalizeKey(final Object value) {
        if (value == null) {
            return NULL_KEY;
        }
        if (value instanceof VariantValue) {
            // A semi-structured value buckets as = compares it: a number by its value whatever its notation
            // or carrier, so PARSE_JSON('1') meets TO_VARIANT(1::FLOAT) and a number a VARIANT column carries
            // unwrapped; a string as a string; an array or an object by the VARIANT order's equality, whatever
            // its key order and its numbers' notation (live-verified).
            final VariantValue variant = (VariantValue) value;
            final Number number = ValueComparisons.variantScalarNumber(variant);
            if (number != null) {
                return normalizeKey(number);
            }
            if (!variant.isContainerValue() && variant.node().isTextual()) {
                return normalizeKey(variant.node().asText());
            }
            return variant;
        }
        if (value instanceof String) {
            // A numeric-looking string buckets like the number it denotes: Snowflake implicitly
            // coerces VARCHAR vs NUMBER equality, so 999001 and '999001' must meet in one bucket.
            // Over-grouping is safe — every candidate pair is re-confirmed by the real condition
            // evaluator — while under-grouping silently loses matches.
            final Double numeric = parseAsDouble((String) value);
            if (numeric != null) {
                return numeric;
            }
            return ((String) value).toUpperCase(Locale.ROOT);
        }
        if (value instanceof Number) {
            // -0.0 and 0 are one value to =, so they share a bucket (live-verified).
            final double numeric = ((Number) value).doubleValue();
            return numeric == 0.0 ? 0.0 : numeric;
        }
        // Every date and timestamp buckets by the moment it names: a zoned one whatever its offset, a naive one
        // and a date's midnight read in the session's zone, as = compares a TIMESTAMP_NTZ with a TIMESTAMP_TZ
        // (live-verified). Two naive values a zone change folds together share a bucket, which is safe.
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).toInstant();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toInstant();
        }
        if (value instanceof LocalDateTime) {
            return ((LocalDateTime) value).atZone(SessionZone.current()).toInstant();
        }
        if (value instanceof LocalDate) {
            return ((LocalDate) value).atStartOfDay(SessionZone.current()).toInstant();
        }
        return value;
    }

    /**
     * The string's numeric value, or null when it does not parse as a number: asked of its characters (see
     * {@link JavaDoubleText}), so a column of texts that spell no number costs a scan of each and no exception.
     */
    private static Double parseAsDouble(final String value) {
        final String trimmed = value.trim();
        return JavaDoubleText.reads(trimmed) ? Double.valueOf(Double.parseDouble(trimmed)) : null;
    }

    /**
     * Evaluate join condition on a pair of rows.
     */
    /**
     * Whether a candidate pair that already AGREES ON THE KEYS also satisfies the join condition. With
     * no condition at all the keys are the whole of it — the shape a comma join takes once its WHERE
     * equality has been pushed down — and the pair matches. Without this, evaluateCondition's
     * no-evaluator answer of FALSE would make such a join return nothing.
     */
    private boolean matchesBeyondKeys(final Row leftRow, final Row rightRow) {
        return joinCondition == null && conditionEvaluator == null
            || evaluateCondition(leftRow, rightRow);
    }

    private boolean evaluateCondition(final Row leftRow, final Row rightRow) {
        if (conditionEvaluator == null) {
            logger.warn("No condition evaluator provided for conditional join");
            return false;
        }

        // A refusal is the statement's rather than this pair's: two collations that disagree in ON are refused
        // however the rows compare, and so is a value the condition cannot compute (live-verified).
        return conditionEvaluator.matches(leftRow, rightRow);
    }

    /**
     * Combine left and right rows.
     */
    private Row combineRows(final Row leftRow, final Row rightRow) {
        final List<Object> combinedValues = new ArrayList<>(leftRow.getValues());
        combinedValues.addAll(rightRow.getValues());
        return Row.of(combinedValues);
    }

    /**
     * Combine left row with NULLs for right columns (for LEFT JOIN unmatched rows).
     */
    private Row combineRowsWithNullRight(final Row leftRow) {
        final List<Object> combinedValues = new ArrayList<>(leftRow.getValues());
        final int rightWidth = rightTable.columnCount();
        for (int i = 0; i < rightWidth; i++) {
            combinedValues.add(null);
        }
        return Row.of(combinedValues);
    }

    /**
     * Combine right row with NULLs for left columns (for RIGHT JOIN unmatched rows).
     */
    private Row combineRowsWithNullLeft(final Row rightRow) {
        final List<Object> combinedValues = new ArrayList<>();
        final int leftWidth = leftTable.columnCount();
        for (int i = 0; i < leftWidth; i++) {
            combinedValues.add(null);
        }
        combinedValues.addAll(rightRow.getValues());
        return Row.of(combinedValues);
    }
}
