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
import dev.frostlake.storage.Row;
import dev.frostlake.types.StringType;
import dev.frostlake.values.ValueRange;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A table function's columns tagged by its calls are tagged alike whether a call hands over its rows or, for each
 * column, whether one of its rows holds a value there: over generated calls, some answering no row, some a column
 * of NULLs alone, some a relation of another width.
 */
public class LateralCallRangesByFlagsTest {

    private static final int WIDTH = 6;

    private static Table shape(final Random random, final int width) {
        final List<TableColumn> columns = new ArrayList<>();
        for (int i = 0; i < width; i++) {
            final TableColumn column = new TableColumn("C" + i, StringType.VARCHAR, true, null, false, false, false);
            final int kind = random.nextInt(3);
            if (kind == 1) {
                column.setValueRange(ValueRange.between(BigDecimal.valueOf(random.nextInt(5)),
                    BigDecimal.valueOf(5 + random.nextInt(50))));
            } else if (kind == 2) {
                column.setValueRange(ValueRange.EMPTY.withNullable(true));
            }
            columns.add(column);
        }
        return new Table("F", columns, false);
    }

    private static String tags(final Table shape) {
        final StringBuilder tags = new StringBuilder();
        for (final TableColumn column : shape.getColumns()) {
            tags.append(column.getValueRange()).append("; ");
        }
        return tags.toString();
    }

    @Test
    public void theFlagsOfACallTagItsColumnsAsItsRowsDo() {
        final Random random = new Random(7L);
        for (int round = 0; round < 300; round++) {
            final Table byRows = shape(new Random(round), WIDTH);
            final Table byFlags = shape(new Random(round), WIDTH);
            final LateralCallRanges fromRows = new LateralCallRanges(byRows);
            final LateralCallRanges fromFlags = new LateralCallRanges(byFlags);
            fromRows.begin();
            fromFlags.begin();
            final int calls = random.nextInt(5);
            for (int call = 0; call < calls; call++) {
                final Table answered = shape(random, random.nextInt(8) == 0 ? WIDTH - 1 : WIDTH);
                final List<Row> rows = new ArrayList<>();
                final boolean[] holdsValue = new boolean[WIDTH];
                final int count = random.nextInt(4);
                for (int r = 0; r < count; r++) {
                    final List<Object> values = new ArrayList<>();
                    for (int i = 0; i < WIDTH; i++) {
                        final Object value = random.nextInt(3) == 0 ? "v" : null;
                        values.add(value);
                        holdsValue[i] |= value != null;
                    }
                    rows.add(new Row(values));
                }
                fromRows.add(answered, rows);
                fromFlags.add(answered, holdsValue);
            }
            assertEquals(fromRows.called(), fromFlags.called(), "round " + round);
            fromRows.apply();
            fromFlags.apply();
            assertEquals(tags(byRows), tags(byFlags), "round " + round);
        }
    }
}
