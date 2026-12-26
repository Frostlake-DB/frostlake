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
package dev.frostlake.features;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A dynamic table refreshed by the change of its input holds what its query answers, row for row and in the query's
 * order, whatever was written to the input: for each shape the rule follows, batches of INSERT, UPDATE, DELETE and
 * MERGE drawn from a fixed seed - some inside a transaction, some rolled back, now and then the whole table
 * truncated and loaded again - are applied, the table is refreshed, and its rows are compared with its query's.
 * Each run goes through both ways the engine applies statements, with and without the engine's own check of every
 * refresh by change against the whole query.
 */
public class DynamicTableDeltaRefreshPropertyTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL AS ";
    private static final String LATEST = "SELECT row_id, k, g, v * 2 AS twice, UPPER(note) AS note, doc:a::INT AS a,"
        + " doc AS doc FROM raw QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k, g ORDER BY ord DESC)";
    private static final String LATEST_FILTERED = "SELECT k, ord, v, items FROM raw r WHERE v % 4 <> 0"
        + " QUALIFY ROW_NUMBER() OVER (PARTITION BY r.k ORDER BY ord, row_id DESC) = 1";
    private static final String ROWS = "SELECT row_id, k, v + 1 AS more, note || '!' AS note FROM raw WHERE v % 3 <> 0";
    private static final String FEW_VALUES = "SELECT g, v % 2 AS odd FROM raw";
    private static final String FLATTENED = "SELECT r.row_id, r.k, f.index AS at, f.value::INT AS item FROM raw r,"
        + " LATERAL FLATTEN(input => r.items) f WHERE f.value::INT <> 5";
    private static final String EVERY_COLUMN = "SELECT * FROM raw";

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private SessionContext other;
    private Random random;
    private int nextRowId;
    private int byChange;
    private int whole;

    private void start(final boolean parallelWrites, final boolean verified, final long seed) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_DYNAMIC_TABLES_VERIFY_DELTA, String.valueOf(verified));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE WAREHOUSE w", session);
        engine.execute("CREATE TABLE raw (row_id INT, k VARCHAR, g INT, ord INT, v INT, note VARCHAR, doc VARIANT,"
            + " items ARRAY)", session);
        other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        random = new Random(seed);
        nextRowId = 1;
        byChange = 0;
        whole = 0;
        insert(session, 12);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
            engine = null;
        }
    }

    private String rowValues(final int rowId) {
        final int items = random.nextInt(4);
        final StringBuilder array = new StringBuilder("ARRAY_CONSTRUCT(");
        for (int i = 0; i < items; i++) {
            array.append(i == 0 ? "" : ", ").append(random.nextInt(8));
        }
        return rowId + ", 'k" + random.nextInt(6) + "', " + random.nextInt(3) + ", " + random.nextInt(5) + ", "
            + random.nextInt(20) + ", 'n" + random.nextInt(4) + "', OBJECT_CONSTRUCT('a', " + random.nextInt(9)
            + ", 'b', 'x" + random.nextInt(3) + "'), " + array + ")";
    }

    private void insert(final SessionContext by, final int rows) {
        final StringBuilder sql = new StringBuilder("INSERT INTO raw ");
        for (int i = 0; i < rows; i++) {
            sql.append(i == 0 ? "SELECT " : " UNION ALL SELECT ").append(rowValues(nextRowId++));
        }
        engine.execute(sql.toString(), by);
    }

    /** One statement drawn from the seed: the kinds of write a table takes. */
    private void write(final SessionContext by) {
        final int kind = random.nextInt(100);
        if (kind < 35) {
            insert(by, 1 + random.nextInt(4));
        } else if (kind < 50) {
            engine.execute("UPDATE raw SET v = v + " + (1 + random.nextInt(3)) + ", ord = " + random.nextInt(5)
                + " WHERE row_id % " + (3 + random.nextInt(5)) + " = " + random.nextInt(3), by);
        } else if (kind < 60) {
            // A row moves to another key.
            engine.execute("UPDATE raw SET k = 'k" + random.nextInt(6) + "', g = " + random.nextInt(3)
                + " WHERE row_id % " + (4 + random.nextInt(6)) + " = " + random.nextInt(4), by);
        } else if (kind < 68) {
            engine.execute("UPDATE raw SET items = ARRAY_CONSTRUCT(" + random.nextInt(8) + ", 5, "
                + random.nextInt(8) + "), doc = OBJECT_CONSTRUCT('a', " + random.nextInt(9) + ") WHERE k = 'k"
                + random.nextInt(6) + "'", by);
        } else if (kind < 82) {
            engine.execute("DELETE FROM raw WHERE row_id % " + (4 + random.nextInt(7)) + " = " + random.nextInt(4), by);
        } else if (kind < 88) {
            engine.execute("DELETE FROM raw WHERE k = 'k" + random.nextInt(6) + "' AND g = " + random.nextInt(3), by);
        } else {
            final int fresh = nextRowId++;
            final int known = 1 + random.nextInt(Math.max(1, nextRowId - 1));
            engine.execute("MERGE INTO raw t USING (SELECT " + known + " AS row_id, " + random.nextInt(20)
                + " AS v UNION ALL SELECT " + fresh + ", " + random.nextInt(20) + ") s ON t.row_id = s.row_id"
                + " WHEN MATCHED THEN UPDATE SET v = s.v, ord = t.ord + 1"
                + " WHEN NOT MATCHED THEN INSERT (row_id, k, g, ord, v, note, doc, items) VALUES (s.row_id, 'k"
                + random.nextInt(6) + "', " + random.nextInt(3) + ", 0, s.v, 'm', OBJECT_CONSTRUCT('a', 1),"
                + " ARRAY_CONSTRUCT(1, 2))", by);
        }
    }

    /** One batch: a statement or two on their own, several in a transaction, or a transaction rolled back. */
    private void batch(final int number, final String last) {
        final int kind = random.nextInt(10);
        if (number % 17 == 16) {
            engine.execute("TRUNCATE TABLE raw", session);
            insert(session, 6 + random.nextInt(6));
        } else if (kind < 5) {
            write(session);
            if (random.nextBoolean()) {
                write(other);
            }
        } else if (kind < 8) {
            final SessionContext by = random.nextBoolean() ? session : other;
            engine.execute("BEGIN", by);
            final int statements = 2 + random.nextInt(3);
            for (int i = 0; i < statements; i++) {
                write(by);
            }
            engine.execute("COMMIT", by);
        } else if (kind < 9) {
            engine.execute("BEGIN", other);
            write(other);
            write(other);
            engine.execute("ROLLBACK", other);
        } else {
            // A refresh asked for inside the transaction that wrote, which then ends either way.
            engine.execute("BEGIN", session);
            write(session);
            engine.execute("ALTER DYNAMIC TABLE " + last + " REFRESH", session);
            write(session);
            engine.execute(random.nextBoolean() ? "COMMIT" : "ROLLBACK", session);
        }
    }

    private List<String> rows(final String sql) {
        final ResultSet rs = engine.executeQuery(sql, session);
        final List<String> out = new ArrayList<>();
        for (final Row row : rs.getRows()) {
            final StringBuilder line = new StringBuilder();
            for (int i = 0; i < rs.getColumns().size(); i++) {
                final Object value = row.getValue(i);
                line.append(i == 0 ? "" : "|").append(value == null ? "NULL"
                    : value.getClass().getSimpleName() + ":" + value);
            }
            out.add(line.toString());
        }
        return out;
    }

    private DynamicTable table(final String name) {
        return engine.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable(name);
    }

    /** The table holds its query's answer: the same rows, each value of the same kind, in the same order. */
    private void assertHoldsItsQuery(final String name, final String query, final String when) {
        assertEquals(rows(query), rows("SELECT * FROM " + name), name + " " + when);
        assertEquals(Arrays.asList("Long:0"), rows("SELECT COUNT(*) FROM (SELECT * FROM " + name + " EXCEPT " + query
            + ")"), name + " holds a row its query does not answer, " + when);
        assertEquals(Arrays.asList("Long:0"), rows("SELECT COUNT(*) FROM (" + query + " EXCEPT SELECT * FROM " + name
            + ")"), name + " lacks a row its query answers, " + when);
        assertEquals(rows("SELECT COUNT(*) FROM (" + query + ")"), rows("SELECT COUNT(*) FROM " + name),
            name + " " + when);
    }

    /** Counts the way a table's last refresh took, and refuses a reason no batch here gives. */
    private void notePath(final String name, final String when) {
        final String path = table(name).getLastRefreshPath();
        if ("DELTA".equals(path)) {
            byChange++;
        } else if (path.startsWith("FULL")) {
            whole++;
            assertTrue(path.equals("FULL: every row of the input was replaced")
                || path.equals("FULL: the input held no row at the last refresh")
                || path.equals("FULL: the session's open transaction holds changes of the input")
                || path.equals("FULL: the input's rows as the last refresh read them are not kept"),
                name + " " + when + ": " + path);
        } else {
            assertEquals("UNCHANGED", path, name + " " + when);
        }
    }

    private void run(final boolean parallelWrites, final boolean verified, final long seed, final String[] names,
                     final String[] queries) {
        run(parallelWrites, verified, seed, names, queries, "", queries);
    }

    /**
     * One run.
     *
     * @param created each table's query as it is created with
     * @param columns the column list the first table declares, or nothing
     * @param queries each table's rows as a query answers them, its own query where the table declares no column
     */
    private void run(final boolean parallelWrites, final boolean verified, final long seed, final String[] names,
                     final String[] created, final String columns, final String[] queries) {
        start(parallelWrites, verified, seed);
        try {
            for (int i = 0; i < names.length; i++) {
                engine.execute("CREATE DYNAMIC TABLE " + names[i] + (i == 0 ? columns : "") + OPTIONS + created[i],
                    session);
                assertHoldsItsQuery(names[i], queries[i], "as created");
            }
            for (int number = 0; number < 40; number++) {
                batch(number, names[names.length - 1]);
                final String when = "after batch " + number + " of seed " + seed + (parallelWrites
                    ? ", statements applied beside each other" : "") + (verified ? ", checked" : "");
                engine.execute("ALTER DYNAMIC TABLE " + names[names.length - 1] + " REFRESH", session);
                for (int i = 0; i < names.length; i++) {
                    assertHoldsItsQuery(names[i], queries[i], when);
                    notePath(names[i].toUpperCase(Locale.ROOT), when);
                }
            }
            assertTrue(byChange > whole * 5, "the tables refresh by change: " + byChange + " times, by the whole"
                + " query " + whole + " times");
        } catch (final RuntimeException failed) {
            fail("seed " + seed + (parallelWrites ? ", statements applied beside each other" : "")
                + (verified ? ", checked" : "") + ": " + failed.getMessage(), failed);
        } finally {
            tearDown();
        }
    }

    private void everyWay(final String[] names, final String[] queries) {
        for (long seed = 1; seed <= 6; seed++) {
            run(false, true, seed, names, queries);
            run(true, true, seed, names, queries);
            run(false, false, seed, names, queries);
            run(true, false, seed, names, queries);
        }
    }

    @Test
    public void theLatestRowOfEachKey() {
        everyWay(new String[] {"latest"}, new String[] {LATEST});
    }

    @Test
    public void theLatestRowOfEachKeyOfTheRowsAConditionKeeps() {
        everyWay(new String[] {"latest_filtered"}, new String[] {LATEST_FILTERED});
    }

    @Test
    public void rowsOfATableUnderACondition() {
        everyWay(new String[] {"kept"}, new String[] {ROWS});
    }

    @Test
    public void rowsThatAreAlikeInEveryValue() {
        everyWay(new String[] {"few"}, new String[] {FEW_VALUES});
    }

    @Test
    public void everyColumnOfATable() {
        everyWay(new String[] {"every"}, new String[] {EVERY_COLUMN});
    }

    @Test
    public void theElementsOfEachRowsArray() {
        everyWay(new String[] {"flat"}, new String[] {FLATTENED});
    }

    @Test
    public void aTableThatDeclaresItsColumns() {
        final String[] names = {"typed"};
        for (long seed = 1; seed <= 4; seed++) {
            run(false, true, seed, names, new String[] {"SELECT row_id, k, v / 4 AS part FROM raw"
                + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY ord DESC, row_id)"},
                " (id, key VARCHAR, quarter NUMBER(10, 1))",
                new String[] {"SELECT row_id AS id, k AS key, (v / 4)::NUMBER(10, 1) AS quarter FROM raw"
                    + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY ord DESC, row_id)"});
            run(true, false, seed, names, new String[] {"SELECT r.row_id, f.value AS item FROM raw r,"
                + " LATERAL FLATTEN(input => r.items) f"}, " (id NUMBER(12, 0), item NUMBER(6, 2))",
                new String[] {"SELECT r.row_id::NUMBER(12, 0) AS id, f.value::NUMBER(6, 2) AS item FROM raw r,"
                    + " LATERAL FLATTEN(input => r.items) f"});
        }
    }

    @Test
    public void aTableThatReadsATableRefreshedByChange() {
        everyWay(new String[] {"latest", "narrow"}, new String[] {
            "SELECT row_id, k, g, v, items FROM raw QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k, g ORDER BY ord"
                + " DESC, row_id DESC)",
            "SELECT k, g AS grp, v * 10 AS tens FROM latest WHERE v % 2 = 0"});
    }

    @Test
    public void aChainOfThreeTables() {
        everyWay(new String[] {"latest", "narrow", "elements"}, new String[] {
            "SELECT row_id, k, g, v, items FROM raw QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY ord"
                + " DESC, row_id DESC)",
            "SELECT row_id, k, items, v FROM latest WHERE v % 5 <> 0",
            "SELECT n.k, n.row_id, e.value::INT AS item FROM narrow n, TABLE(FLATTEN(input => n.items)) e"});
    }
}
