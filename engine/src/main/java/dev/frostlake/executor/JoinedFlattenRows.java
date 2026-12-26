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

import dev.frostlake.functions.table.FlattenRows;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantValue;

import java.util.ArrayList;
import java.util.List;

/**
 * The rows a FLATTEN answers for one left row, each written straight behind that row's values: the joined row
 * is built once, with no row of the function's own between.
 */
final class JoinedFlattenRows implements FlattenRows {

    /** FLATTEN's columns. */
    static final int WIDTH = 6;

    private final List<Row> joined;
    /** Whether a row of the call now answered holds a value in each of the function's columns. */
    private final boolean[] holdsValue = new boolean[WIDTH];
    private List<Object> left;
    private Row leftRow;

    /**
     * @param joined where the joined rows go
     */
    JoinedFlattenRows(final List<Row> joined) {
        this.joined = joined;
    }

    /**
     * Starts the rows of one left row.
     *
     * @param row the row the function is called for
     */
    void begin(final Row row) {
        leftRow = row;
        left = row.getValues();
        for (int i = 0; i < WIDTH; i++) {
            holdsValue[i] = false;
        }
    }

    @Override
    public void add(final Long sequence, final String key, final String path, final Long index, final Object value,
                    final VariantValue container) {
        final List<Object> values = new ArrayList<>(left.size() + WIDTH);
        values.addAll(left);
        values.add(sequence);
        values.add(key);
        values.add(path);
        values.add(index);
        values.add(value);
        values.add(container);
        holdsValue[0] = true;
        holdsValue[1] |= key != null;
        holdsValue[2] |= path != null;
        holdsValue[3] |= index != null;
        holdsValue[4] |= value != null;
        holdsValue[5] |= container != null;
        joined.add(QueryMemory.charge(new Row(values), leftRow));
    }

    /**
     * @return for each of the function's columns, whether a row answered since {@link #begin} holds a value there
     */
    boolean[] holdsValue() {
        return holdsValue;
    }
}
