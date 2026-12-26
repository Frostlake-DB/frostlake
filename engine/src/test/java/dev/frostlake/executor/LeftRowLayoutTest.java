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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The names of a left row bound through a layout worked out once are the names worked out for that row alone: the
 * same names in the same order, each bound to the same value, the record of collated columns included - over
 * generated relations whose columns fold to one another, repeat between relations and under aliases, hold NULLs,
 * and over rows shorter than their relations. Names bound before and handed back hold the next row's values.
 */
public class LeftRowLayoutTest {

    private static final String[] COLUMN_NAMES = {"ID", "id", "Id", "ARR", "arr", "N", "n", "V", "kk", "KK", "a b", "x.y"};

    private static final String[] RELATION_NAMES = {"T", "t", "U", "Mixed", "P"};

    private static final String[] KEYS = {"T", "U", "A", "a", "B", "MIXED", "t"};

    private static Table relation(final Random random, final String name) {
        final List<TableColumn> columns = new ArrayList<>();
        final int count = 1 + random.nextInt(5);
        final List<String> taken = new ArrayList<>();
        while (columns.size() < count) {
            final String column = COLUMN_NAMES[random.nextInt(COLUMN_NAMES.length)];
            if (taken.contains(column)) {
                continue;
            }
            taken.add(column);
            final TableColumn made = new TableColumn(column, StringType.VARCHAR, true, null, false, false, false);
            if (random.nextInt(4) == 0) {
                made.setCollation("en-ci");
            }
            columns.add(made);
        }
        return new Table(name, columns, false);
    }

    private static Row row(final Random random, final int width) {
        final List<Object> values = new ArrayList<>();
        for (int i = 0; i < width; i++) {
            values.add(random.nextInt(3) == 0 ? null : "v" + random.nextInt(1000));
        }
        return new Row(values);
    }

    /** A map's names in the order it holds them, each with its value. */
    private static List<String> entries(final Map<String, Object> names) {
        final List<String> entries = new ArrayList<>();
        for (final Map.Entry<String, Object> name : names.entrySet()) {
            entries.add(name.getKey() + "=" + name.getValue());
        }
        return entries;
    }

    @Test
    public void aLayoutBindsARowAsTheRowAloneIsBound() {
        final Random random = new Random(20261224L);
        for (int round = 0; round < 400; round++) {
            final List<Table> tables = new ArrayList<>();
            final Map<String, Table> scope = new LinkedHashMap<>();
            final int relations = 1 + random.nextInt(3);
            int width = 0;
            for (int r = 0; r < relations; r++) {
                final Table table = relation(random, RELATION_NAMES[random.nextInt(RELATION_NAMES.length)]);
                tables.add(table);
                width += table.columnCount();
                final int keys = random.nextInt(3);
                for (int k = 0; k < keys; k++) {
                    scope.put(KEYS[random.nextInt(KEYS.length)], table);
                }
                if (keys == 0) {
                    scope.put(table.getName(), table);
                }
            }
            // A row of the relations' width, one shorter and one longer.
            final int rowWidth = Math.max(0, width - 1 + random.nextInt(3));
            final List<String> merged = random.nextInt(4) == 0 ? Arrays.asList("ID", "kk") : null;
            final LeftRowLayout layout = LeftRowLayout.of(scope, tables, rowWidth);
            LeftRowNames spare = null;
            for (int rows = 0; rows < 4; rows++) {
                final Row leftRow = row(random, rowWidth);
                final LeftRowNames alone = QueryExecutor.lateralContextOf(leftRow, scope, tables, merged);
                final LeftRowNames bound = QueryExecutor.lateralContextOf(leftRow, layout, spare, tables, merged);
                final String where = "round " + round + ", row " + rows;
                assertEquals(entries(alone), entries(bound), where);
                for (final Map.Entry<String, Object> name : alone.entrySet()) {
                    if (!(name.getValue() instanceof Map)) {
                        assertSame(name.getValue(), bound.get(name.getKey()), where + ", " + name.getKey());
                    }
                }
                if (spare != null) {
                    assertSame(spare, bound, where);
                }
                spare = bound;
            }
        }
    }

    @Test
    public void aLayoutIsOfTheRowsOfItsWidthAndCountsItself() {
        final List<TableColumn> columns = new ArrayList<>();
        columns.add(new TableColumn("A", StringType.VARCHAR, true, null, false, false, false));
        columns.add(new TableColumn("b", StringType.VARCHAR, true, null, false, false, false));
        final Table table = new Table("T", columns, false);
        final Map<String, Table> scope = new LinkedHashMap<>();
        scope.put("X", table);
        final long before = LeftRowLayout.laidOut();
        final LeftRowLayout layout = LeftRowLayout.of(scope, Arrays.asList(table), 2);
        assertEquals(1, LeftRowLayout.laidOut() - before);
        assertEquals(true, layout.fits(new Row(Arrays.<Object>asList("1", "2"))));
        assertEquals(false, layout.fits(new Row(Arrays.<Object>asList("1"))));
        assertEquals(Arrays.asList("A", "X.A", "B", "X.B", "b", "X.b"), Arrays.asList(layout.names()));
        assertEquals(true, layout.holds("X.b"));
        assertEquals(false, layout.holds("x.b"));
        final LeftRowNames names = layout.bind(new Row(Arrays.<Object>asList("1", "2")), null);
        assertNotNull(names);
        assertEquals("2", names.get("B"));
        assertEquals("2", names.get("X.b"));
        assertEquals("1", names.get("X.A"));
        assertEquals(false, names.containsKey("T.A"));
        assertEquals(6, names.size());
    }
}
