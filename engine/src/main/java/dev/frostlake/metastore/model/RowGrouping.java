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
package dev.frostlake.metastore.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lays rows out grouped by a column of a clustering key: the rows that hold one value of the column stand together,
 * the values in the order in which the rows first show them, and the rows of one value in the order they stood in.
 * Nothing is compared for order - two rows are of one group where their values are equal as the values themselves
 * tell - so the grouping takes any type, and rows already grouped come back as the list they are.
 *
 * <p>A column that does not group - more than one value for every {@link #ROWS_A_VALUE} rows - leaves the rows as
 * they stand: grouping them would put every row in a group of its own.
 */
final class RowGrouping {

    /** A column groups rows where it holds at most one value for this many of them. */
    static final int ROWS_A_VALUE = 8;

    /** The fewest values the rows may hold however few they are. */
    private static final int VALUES_ALLOWED = 16;

    private static final Object NULL = new Object();

    private RowGrouping() {
    }

    /**
     * The rows grouped by a column.
     *
     * @param rows   the rows, each as its values
     * @param column the position of the column
     * @return the rows in grouped order: a new list, or {@code rows} itself where that is the order they stand in
     *         or the column does not group them
     */
    static List<List<Object>> grouped(final List<List<Object>> rows, final int column) {
        final int size = rows.size();
        final int allowed = Math.max(VALUES_ALLOWED, size / ROWS_A_VALUE);
        final Map<Object, Integer> numbers = new HashMap<Object, Integer>();
        final List<int[]> counts = new ArrayList<int[]>();
        final int[] group = new int[size];
        boolean inOrder = true;
        int last = 0;
        for (int i = 0; i < size; i++) {
            final List<Object> row = rows.get(i);
            final Object value = column < row.size() ? row.get(column) : null;
            final Object key = value == null ? NULL : value;
            Integer number = numbers.get(key);
            if (number == null) {
                if (counts.size() >= allowed) {
                    return rows;
                }
                number = Integer.valueOf(counts.size());
                numbers.put(key, number);
                counts.add(new int[1]);
            }
            final int at = number.intValue();
            counts.get(at)[0]++;
            group[i] = at;
            inOrder &= at >= last;
            last = at;
        }
        if (inOrder) {
            return rows;
        }
        // Where each value's rows begin; a row goes to the next free place of its value, in the order it stood in.
        final int[] place = new int[counts.size()];
        for (int g = 1; g < place.length; g++) {
            place[g] = place[g - 1] + counts.get(g - 1)[0];
        }
        final List<List<Object>> laidOut = new ArrayList<List<Object>>(Collections.nCopies(size, (List<Object>) null));
        for (int i = 0; i < size; i++) {
            laidOut.set(place[group[i]]++, rows.get(i));
        }
        return laidOut;
    }
}
