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
package dev.frostlake.storage;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rows stored through the shared values of their columns: which cells take the object of an equal value written
 * before, which never do, that a row handed in is never changed, and that a table and a dynamic table of an engine
 * with the switch on hold one object for a column's equal values while an engine with it off holds what was
 * written.
 */
public class SharedCellsTest {

    private static LocalDateTime time(final int second) {
        return LocalDateTime.of(2024, 1, 1, 0, 0, second);
    }

    @Test
    public void anEqualPlainValueOfAColumnIsStoredAsTheObjectWrittenBefore() {
        final SharedCells cells = new SharedCells();
        final Row first = new Row(new String("ACTIVE"), time(1), Long.valueOf(1000), new BigDecimal("1.10"));
        final Row second = new Row(new String("ACTIVE"), time(1), Long.valueOf(1000), new BigDecimal("1.10"));
        assertSame(first, cells.shared(first));
        final Row stored = cells.shared(second);
        assertNotSame(second, stored);
        assertEquals(second, stored);
        for (int i = 0; i < 4; i++) {
            assertSame(first.getValue(i), stored.getValue(i));
            assertNotSame(first.getValue(i), second.getValue(i));
        }
        assertEquals(4L, cells.sharedCells());
    }

    @Test
    public void aValueStandsOnlyForAnEqualValueOfItsOwnClassInItsOwnColumn() {
        final SharedCells cells = new SharedCells();
        cells.shared(new Row(Long.valueOf(1000), new BigDecimal("1.10"), Double.valueOf(0.0), "a", "x"));
        final Row other = new Row(Integer.valueOf(1000), new BigDecimal("1.1"), Double.valueOf(-0.0), "A", "a");
        final Row stored = cells.shared(other);
        assertSame(other, stored);
        assertEquals(0L, cells.sharedCells());
        // Each value took the place of the one before it in its column: the next equal row shares them.
        final Row again = cells.shared(new Row(Integer.valueOf(1000), new BigDecimal("1.1"), Double.valueOf(-0.0),
            new String("A"), new String("a")));
        for (int i = 0; i < 5; i++) {
            assertSame(other.getValue(i), again.getValue(i));
        }
        assertEquals("[1000, 1.1, -0.0, A, a]", again.toString());
        assertEquals(Integer.class, again.getValue(0).getClass());
        assertEquals(1, ((BigDecimal) again.getValue(1)).scale());
    }

    @Test
    public void aValueOfNoPlainKindAndALongTextAreStoredAsTheObjectsTheyAre() {
        final SharedCells cells = new SharedCells();
        final String longText = "x".repeat(SharedCells.LONGEST + 1);
        final String longest = "y".repeat(SharedCells.LONGEST);
        final byte[] bytes = {1, 2};
        final List<Object> listed = new ArrayList<Object>(Arrays.<Object>asList("a"));
        cells.shared(new Row(VariantValue.of("{\"a\":1}"), longText, longest, bytes, listed, null));
        final Row row = new Row(VariantValue.of("{\"a\":1}"), new String(longText), new String(longest),
            new byte[] {1, 2}, new ArrayList<Object>(listed), null);
        final Object[] given = row.getValues().toArray();
        final Row stored = cells.shared(row);
        assertSame(given[0], stored.getValue(0));
        assertSame(given[1], stored.getValue(1));
        assertNotSame(given[2], stored.getValue(2));
        assertEquals(longest, stored.getValue(2));
        assertSame(given[3], stored.getValue(3));
        assertSame(given[4], stored.getValue(4));
        assertEquals(1L, cells.sharedCells());
        // The row handed in holds what it held.
        for (int i = 0; i < given.length; i++) {
            assertSame(given[i], row.getValue(i));
        }
    }

    @Test
    public void aRowKeptAsAListIsLeftAsItIsAndItsSharedFormIsANewList() {
        final SharedCells cells = new SharedCells();
        final List<Object> first = new ArrayList<Object>(Arrays.<Object>asList(time(5), "INACTIVE", null));
        final List<Object> second = new ArrayList<Object>(Arrays.<Object>asList(time(5), new String("INACTIVE"),
            null));
        final Object ownTime = second.get(0);
        assertSame(first, cells.shared(first, 0));
        final List<Object> stored = cells.shared(second, 0);
        assertNotSame(second, stored);
        assertEquals(second, stored);
        assertSame(first.get(0), stored.get(0));
        assertSame(first.get(1), stored.get(1));
        assertSame(ownTime, second.get(0));
        // A row whose cells are the shared objects already is kept as the list it is.
        assertSame(stored, cells.shared(stored, 0));
    }

    @Test
    public void aColumnWhoseValuesSeldomRepeatIsLeftAloneAndAColumnOfManyValuesStillShares() {
        final SharedCells cells = new SharedCells();
        // Column 0 never repeats, column 1 holds 600 values in turn: more than its first table holds.
        for (int i = 0; i < 40_000; i++) {
            cells.shared(new Row(Long.valueOf(1_000_000L + i), time(0).plusSeconds(i % 600)));
        }
        final long shared = cells.sharedCells();
        assertTrue(shared > 20_000, "cells shared: " + shared);
        final Map<Object, Boolean> objects = new IdentityHashMap<Object, Boolean>();
        for (int i = 0; i < 6_000; i++) {
            final Row stored = cells.shared(new Row(Long.valueOf(1_000_000L + i % 3), time(0).plusSeconds(i % 600)));
            objects.put(stored.getValue(1), Boolean.TRUE);
            // A column that rests stores what it is given.
            assertNotSame(Long.valueOf(1_000_000L + i % 3), stored.getValue(0));
        }
        assertTrue(objects.size() >= 600 && objects.size() < 700, "objects held for 600 values: " + objects.size());
    }

    private static DatabaseEngine engine(final boolean sharedCells) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STORAGE_SHARED_CELLS, String.valueOf(sharedCells));
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE WAREHOUSE w");
        engine.execute("CREATE TABLE t (id INT, state VARCHAR, seen TIMESTAMP_NTZ, doc VARIANT)");
        engine.execute("""
            INSERT INTO t SELECT SEQ4(), IFF(SEQ4() % 3 = 0, 'ACT' || 'IVE', 'INACT' || 'IVE'),
                DATEADD('hour', SEQ4() % 5, '2024-01-01'::TIMESTAMP_NTZ), PARSE_JSON('{"k":' || SEQ4() % 2 || '}')
            FROM TABLE(GENERATOR(ROWCOUNT => 3000))""");
        engine.execute("UPDATE t SET seen = DATEADD('hour', 5, seen) WHERE id % 10 = 0");
        engine.execute("""
            CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = w AS
            SELECT id, LOWER(state) AS state, DATEADD('day', 1, seen) AS seen, doc FROM t""");
        engine.execute("INSERT INTO t SELECT id + 3000, state, seen, doc FROM t WHERE id < 500");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        return engine;
    }

    /** How many objects a column of the stored rows holds. */
    private static int objects(final List<? extends List<Object>> rows, final int column) {
        final Map<Object, Boolean> objects = new IdentityHashMap<Object, Boolean>();
        for (final List<Object> row : rows) {
            objects.put(row.get(column), Boolean.TRUE);
        }
        return objects.size();
    }

    private static List<List<Object>> stored(final DatabaseEngine engine) {
        final List<List<Object>> rows = new ArrayList<List<Object>>();
        for (final Row row : engine.getStorageEngine().getTableStorage("D.PUBLIC.T").scan()) {
            rows.add(row.getValues());
        }
        return rows;
    }

    @Test
    public void aTableAndADynamicTableHoldOneObjectForAColumnsEqualValuesWhereTheSwitchIsOn() {
        final DatabaseEngine engine = engine(true);
        try {
            final List<List<Object>> rows = stored(engine);
            assertEquals(3500, rows.size());
            assertEquals(2, objects(rows, 1));
            assertEquals(6, objects(rows, 2));
            // A semi-structured value is the object that was written: a row written from another row holds its.
            assertEquals(3000, objects(rows, 3));
            final DynamicTable table = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("DT");
            final List<List<Object>> held = table.lastRefresh().heldRows();
            assertEquals(3500, held.size());
            assertEquals(2, objects(held, 1));
            assertEquals(6, objects(held, 2));
            // The rows as the next refresh compares them hold the same objects.
            final List<List<Object>> image = table.getRefreshImage();
            assertEquals(2, objects(image, 1));
            assertEquals(6, objects(image, 2));
            assertSame(held.get(0).get(2), image.get(0).get(2));
            assertEquals("[[3500, 2, 6, 2, 6]]", engine.executeQuery("""
                SELECT COUNT(*), COUNT(DISTINCT t.state), COUNT(DISTINCT t.seen), COUNT(DISTINCT dt.state),
                    COUNT(DISTINCT dt.seen) FROM t JOIN dt ON t.id = dt.id""").getRows().toString());
        } finally {
            engine.shutdown();
        }
    }

    /**
     * A refresh that reads its query whole, after the values the table's columns held have all given way to
     * others: the first row was written again, with a new object for the time every row holds.
     */
    private static void aRowARefreshKeepsStaysTheObjectItWas(final boolean deltaRefresh) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STORAGE_SHARED_CELLS, "true");
        config.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_DELTA_REFRESH, String.valueOf(deltaRefresh));
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE d.PUBLIC");
            engine.execute("CREATE WAREHOUSE w");
            engine.execute("CREATE TABLE t (id INT, seen TIMESTAMP_NTZ, n INT)");
            engine.execute("INSERT INTO t SELECT SEQ4(), '2024-01-01 00:00:00', 0"
                + " FROM TABLE(GENERATOR(ROWCOUNT => 400))");
            engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = w AS"
                + " SELECT id, DATEADD('day', 1, seen) AS seen, n FROM t");
            final DynamicTable table = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("DT");
            final DynamicTableRefresh before = table.lastRefresh();
            assertEquals(1, objects(before.heldRows(), 1));
            // Other values pass through the table's columns until none of the first is left.
            for (int i = 0; i < 40_000; i++) {
                table.sharedCells().shared(new ArrayList<Object>(Arrays.<Object>asList(Long.valueOf(1_000_000L + i),
                    time(0).plusSeconds(i % 3000), Long.valueOf(2_000_000L + i))), 0);
            }
            engine.execute("UPDATE t SET n = 1 WHERE id = 0");
            engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
            final DynamicTableRefresh after = table.lastRefresh();
            assertEquals(400, after.size());
            assertEquals(399, after.rowsSharedWith(before));
            assertEquals("[[400, 1, 1]]", engine.executeQuery(
                "SELECT COUNT(*), COUNT(DISTINCT seen), SUM(n) FROM dt").getRows().toString());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aRowARefreshByTheWholeQueryKeepsStaysTheObjectItWas() {
        aRowARefreshKeepsStaysTheObjectItWas(false);
    }

    @Test
    public void aRowARefreshByChangeKeepsStaysTheObjectItWas() {
        aRowARefreshKeepsStaysTheObjectItWas(true);
    }

    @Test
    public void whereTheSwitchIsOffEveryRowHoldsWhatWasWritten() {
        final DatabaseEngine engine = engine(false);
        try {
            final TableStorage storage = engine.getStorageEngine().getTableStorage("D.PUBLIC.T");
            assertEquals(0L, storage.sharedCells());
            // Equal timestamps are one object whatever the switch says (the table of recent timestamps).
            assertEquals(6, objects(stored(engine), 2));
            final DynamicTable table = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable("DT");
            assertEquals(0L, table.sharedCells().sharedCells());
            assertEquals(6, objects(table.lastRefresh().heldRows(), 2));
            assertEquals(3500, objects(table.lastRefresh().heldRows(), 1));
            assertEquals("[[3500, 2, 6, 2, 6]]", engine.executeQuery("""
                SELECT COUNT(*), COUNT(DISTINCT t.state), COUNT(DISTINCT t.seen), COUNT(DISTINCT dt.state),
                    COUNT(DISTINCT dt.seen) FROM t JOIN dt ON t.id = dt.id""").getRows().toString());
        } finally {
            engine.shutdown();
        }
    }
}
