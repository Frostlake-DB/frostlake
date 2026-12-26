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

import dev.frostlake.executor.expressions.CollationSpec;
import dev.frostlake.executor.expressions.ExpressionArithmetic;
import dev.frostlake.executor.expressions.ExpressionCollation;
import dev.frostlake.executor.operators.JoinConditionEvaluator;
import dev.frostlake.executor.operators.JoinOperator;
import dev.frostlake.functions.CollationMatching;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;

import java.util.ArrayList;
import java.util.List;

/**
 * The keys of a USING or a NATURAL join, an ASOF one's among them, as a test of a pair of rows: every key is equal on
 * both sides. Each is read by its column's place on its side, so the names and aliases of the sides decide nothing.
 */
final class UsingJoinKeys implements JoinConditionEvaluator {

    private final int[] leftIdx;
    private final int[] rightIdx;
    private final int[][] leftMerged;
    private final int[][] rightMerged;
    private final CollationSpec[] collations;
    private final boolean hashable;

    /**
     * @param leftTable   the relation joined so far
     * @param rightTable  the joined relation
     * @param joinColumns the keys' names
     */
    UsingJoinKeys(final Table leftTable, final Table rightTable, final List<String> joinColumns) {
        // Each join column's per-side index is a per-JOIN fact — resolve once here, not per
        // candidate pair inside matches().
        leftIdx = new int[joinColumns.size()];
        rightIdx = new int[joinColumns.size()];
        // A side that is itself a USING join of a key reads the key's merged value (see mergedKeySlots).
        leftMerged = new int[joinColumns.size()][];
        rightMerged = new int[joinColumns.size()][];
        // Each key compares under the collation its two columns settle on, as the ON form's = does.
        collations = new CollationSpec[joinColumns.size()];
        boolean alike = joinColumns.size() > 0;
        for (int i = 0; i < joinColumns.size(); i++) {
            leftIdx[i] = leftTable.getColumnIndex(joinColumns.get(i));
            rightIdx[i] = rightTable.getColumnIndex(joinColumns.get(i));
            leftMerged[i] = mergedKeySlots(leftTable, joinColumns.get(i));
            rightMerged[i] = mergedKeySlots(rightTable, joinColumns.get(i));
            if (leftIdx[i] < 0 || rightIdx[i] < 0) {
                alike = false;
                continue;
            }
            final TableColumn leftColumn = leftTable.columnsView().get(leftIdx[i]);
            final TableColumn rightColumn = rightTable.columnsView().get(rightIdx[i]);
            collations[i] = ExpressionCollation.combine(keyCollation(rightColumn), keyCollation(leftColumn))
                .toRules();
            // Keys hash alike only where equality is the values' own: no collation, and one family of types.
            alike = alike && leftMerged[i] == null && rightMerged[i] == null && collations[i] == null
                && sameKeyFamily(leftColumn.getDataType(), rightColumn.getDataType());
        }
        hashable = alike;
    }

    /** Whether keys that are equal hash alike, so that a join may look a row's pairs up by them. */
    boolean isHashable() {
        return hashable;
    }

    /** Has a join look its pairs up by the keys, where they hash alike; the test confirms each pair. */
    void applyTo(final JoinOperator join) {
        if (hashable) {
            join.withEquiKeys(leftIdx, rightIdx);
        }
    }

    @Override
    public boolean matches(final Row leftRow, final Row rightRow) {
        for (int i = 0; i < leftIdx.length; i++) {
            if (leftIdx[i] < 0 || rightIdx[i] < 0) {
                return false;
            }
            final Object lv = usingKeyValue(leftRow, leftIdx[i], leftMerged[i]);
            final Object rv = usingKeyValue(rightRow, rightIdx[i], rightMerged[i]);
            // A key is matched by equality, which a NULL never satisfies: two NULL keys do not join
            // (live-verified).
            if (lv == null || rv == null) {
                return false;
            }
            // The keys compare as the ON form's = compares them: 1 joins 1.00, a text key against a number
            // is read as a number (and refused where it reads as none), and a collation decides two texts
            // (live-verified).
            final boolean equal = collations[i] != null && lv instanceof String && rv instanceof String
                ? CollationMatching.equalUnder(collations[i], lv, rv) : ExpressionArithmetic.equals(lv, rv);
            if (!equal) {
                return false;
            }
        }
        return true;
    }

    /**
     * Where a USING key's merged value is read on a side that is itself a USING or NATURAL join of the key: every
     * column of the side spelled as the key, the visible one and the copies hidden from the star, whose first value
     * that is not NULL is the key's value there - the value the side prints for it, which a LEFT, a RIGHT and a FULL
     * join each settle on. Null for a side that holds the key once.
     *
     * @param side the side's relation
     * @param key  the key's name
     * @return the slots, in column order, or null
     */
    private static int[] mergedKeySlots(final Table side, final String key) {
        if (side.getJoinKeyNames() == null || !side.getJoinKeyNames().contains(key)) {
            return null;
        }
        final List<Integer> slots = new ArrayList<>();
        final List<TableColumn> columns = side.getColumns();
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).getName().equals(key)) {
                slots.add(i);
            }
        }
        if (slots.size() < 2) {
            return null;
        }
        final int[] merged = new int[slots.size()];
        for (int i = 0; i < merged.length; i++) {
            merged[i] = slots.get(i);
        }
        return merged;
    }

    /** A USING key's value on one side of a row: its one slot's, or the first that is not NULL of its merged ones. */
    private static Object usingKeyValue(final Row row, final int slot, final int[] merged) {
        if (merged == null) {
            return DeferredFault.read(row.getValue(slot));
        }
        for (final int at : merged) {
            if (at < row.getValues().size()) {
                final Object value = DeferredFault.read(row.getValue(at));
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /** The collation a join key's column carries, as a comparison with it reads it. */
    private static ExpressionCollation keyCollation(final TableColumn column) {
        if (column.getCollation() == null) {
            return ExpressionCollation.NONE;
        }
        return column.isCollationExplicit() ? ExpressionCollation.explicit(column.getCollation())
            : ExpressionCollation.column(column.getCollation());
    }

    /** Whether two key types are of one family whose equal values hash alike: two numbers, or two of one type. */
    private static boolean sameKeyFamily(final DataType left, final DataType right) {
        if (left == null || right == null) {
            return false;
        }
        return left instanceof NumericType && right instanceof NumericType || left.getClass() == right.getClass();
    }
}
