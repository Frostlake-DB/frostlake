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

import dev.frostlake.values.VariantValue;

import java.util.Arrays;
import java.util.List;

/**
 * Tells whether a refresh computed from the change of a dynamic table's input leaves what a refresh computed from
 * the table's whole query leaves: the same rows with the same values, of the same kinds, in the same order, under
 * the same identities, in the same micro-partitions, and the same statistics. The engine asks it for every refresh
 * by change while {@code dynamicTables.verifyDelta} is on.
 */
final class DynamicTableDeltaVerifier {

    private DynamicTableDeltaVerifier() {
    }

    /**
     * The first difference between two computed refreshes.
     *
     * @param byChange the refresh computed from the change of the input
     * @param whole    the refresh computed from the whole query
     * @return what differs, or null where nothing does
     */
    static String difference(final DynamicTableRefreshComputed byChange, final DynamicTableRefreshComputed whole) {
        if (byChange.values.size() != whole.values.size()) {
            return byChange.values.size() + " rows by change, " + whole.values.size() + " by the query";
        }
        for (int r = 0; r < whole.values.size(); r++) {
            final List<Object> left = byChange.values.get(r);
            final List<Object> right = whole.values.get(r);
            if (left.size() != right.size()) {
                return "row " + r + " has " + left.size() + " values by change, " + right.size() + " by the query";
            }
            for (int c = 0; c < left.size(); c++) {
                if (!same(left.get(c), right.get(c))) {
                    return "row " + r + ", column " + (c + 1) + ": " + shown(left.get(c)) + " by change, "
                        + shown(right.get(c)) + " by the query";
                }
            }
            if (!byChange.image.get(r).equals(whole.image.get(r))) {
                return "row " + r + " compares as another row";
            }
        }
        if (byChange.ids == null != (whole.ids == null) || byChange.ids != null && !byChange.ids.equals(whole.ids)) {
            return "the rows' identities";
        }
        if (!Arrays.equals(byChange.changed, whole.changed)) {
            return "the statistics: " + Arrays.toString(byChange.changed) + " by change, "
                + Arrays.toString(whole.changed) + " by the query";
        }
        if (!byChange.laid.equals(whole.laid)) {
            return "the micro-partitions the rows lie in";
        }
        return null;
    }

    private static boolean same(final Object left, final Object right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null || left.getClass() != right.getClass()) {
            return false;
        }
        return left instanceof VariantValue ? ((VariantValue) left).text().equals(((VariantValue) right).text())
            : left.equals(right);
    }

    private static String shown(final Object value) {
        return value == null ? "NULL" : value.getClass().getSimpleName() + " " + value;
    }
}
