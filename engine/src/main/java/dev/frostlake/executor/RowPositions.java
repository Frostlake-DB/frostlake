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

import dev.frostlake.storage.Row;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where each row of a statement's target stands, asked as the rows its WHERE kept arrive. A row is known by
 * identity and never by its values: two stored rows of the same values are two rows, and an UPDATE or a DELETE
 * writes each at its own position. A row that stands at several positions answers each of them once, in order.
 *
 * <p>The rows a filter kept arrive in the target's order, so each is looked for from where the one before it stood: a
 * statement that writes few rows of a large target looks at references alone. The first row that does not come in that
 * order has every position left written down, by the row that stands there.
 */
final class RowPositions {

    private final List<Row> rows;
    /** The positions answered so far, asked only once some row came out of the target's order. */
    private final BitSet answered = new BitSet();
    /** Where the next row is looked for first. */
    private int next;
    /** The positions left of each row, in order; null while the rows come in the target's order. */
    private Map<Row, ArrayDeque<Integer>> left;

    /**
     * @param rows the target's rows, in the order their positions count; the list does not change while it is asked
     */
    RowPositions(final List<Row> rows) {
        this.rows = rows;
    }

    /**
     * The position of a row that reached the statement's write, each position answered once.
     *
     * @param row a row of the target
     * @return its next position not yet answered, or null when it has none left
     */
    Integer take(final Row row) {
        if (left == null) {
            for (int i = next; i < rows.size(); i++) {
                if (rows.get(i) == row) {
                    next = i + 1;
                    answered.set(i);
                    return Integer.valueOf(i);
                }
            }
            left = positionsLeft();
        }
        final ArrayDeque<Integer> held = left.get(row);
        return held == null ? null : held.poll();
    }

    private Map<Row, ArrayDeque<Integer>> positionsLeft() {
        final Map<Row, ArrayDeque<Integer>> positions = new IdentityHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            if (answered.get(i)) {
                continue;
            }
            ArrayDeque<Integer> held = positions.get(rows.get(i));
            if (held == null) {
                held = new ArrayDeque<>(1);
                positions.put(rows.get(i), held);
            }
            held.add(Integer.valueOf(i));
        }
        return positions;
    }
}
