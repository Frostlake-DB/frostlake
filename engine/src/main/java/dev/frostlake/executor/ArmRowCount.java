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

import dev.frostlake.executor.operators.RowsProvider;
import dev.frostlake.storage.Row;
import dev.frostlake.values.FloorRows;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Finds, among the rows a UNION ALL lists part after part, those that come under one arm's aggregation policy. */
final class ArmRowCount {

    private final FloorRows counted;
    private final int part;
    private final FloorRows own;
    private final RowsProvider armRows;

    /**
     * @param counted what takes the rows found
     * @param part    the part the arm stands in
     * @param own     those of the arm's rows its policy counts, or null for all of them
     * @param armRows the arm's rows, listed as the part's are
     */
    ArmRowCount(final FloorRows counted, final int part, final FloorRows own, final RowsProvider armRows) {
        this.counted = counted;
        this.part = part;
        this.own = own;
        this.armRows = armRows;
    }

    /**
     * Takes the arm's rows from the union's.
     *
     * @param rows  the union's rows
     * @param sizes how many each part gives
     */
    void count(final List<Row> rows, final List<Integer> sizes) {
        int from = 0;
        for (int i = 0; i < part; i++) {
            from += sizes.get(i).intValue();
        }
        final List<Row> before = own != null && own.isKnown() ? armRows.rows() : null;
        counted.begin();
        final Map<List<Object>, Integer> met = new HashMap<>();
        for (int i = 0; i < sizes.get(part).intValue(); i++) {
            Object row = Integer.valueOf(i);
            if (before != null) {
                final List<Object> values = new ArrayList<>(before.get(i).getValues());
                final List<Object> known = own.rowsOf(values);
                if (known.isEmpty()) {
                    continue;
                }
                final int times = met.containsKey(values) ? met.get(values).intValue() : 0;
                met.put(values, Integer.valueOf(times + 1));
                row = known.get(times % known.size());
            }
            counted.add(rows.get(from + i).getValues(), row);
        }
    }
}
