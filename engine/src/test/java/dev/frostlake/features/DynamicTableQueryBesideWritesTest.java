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
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.StatementReadSet;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.transaction.OptimisticRead;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A query of a dynamic table answers the rows of the table's last refresh and plans the table's query for its columns
 * alone, asking nothing of the tables that query names: they are not read. Where sessions compute beside each other
 * ({@code concurrency.parallelWrites}) a write to one of them while the query runs therefore does not make it run
 * again; a refresh published meanwhile does, and so does a write to a table whose own rows the query read. The query
 * is held in the middle by a function it calls, declared IMMUTABLE so that the query reads without holding the data.
 */
public class DynamicTableQueryBesideWritesTest {

    private static final long PATIENCE_SECONDS = 120;
    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL AS ";

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private ConcurrentDatabaseEngine engine;
    private SessionContext reader;
    private SessionContext writer;

    /** What the held statement calls: its first call stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        CALLS.incrementAndGet();
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        CALLS.set(0);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        reader = engine.createSession();
        engine.execute("CREATE DATABASE d", reader);
        engine.execute("USE d.PUBLIC", reader);
        engine.execute("CREATE WAREHOUSE w", reader);
        engine.execute("CREATE TABLE src (id INT, day DATE, k VARCHAR, v INT)", reader);
        engine.execute("INSERT INTO src VALUES (1, '2026-01-01', 'a', 10), (2, '2026-01-02', 'a', 20),"
            + " (3, '2026-01-03', 'b', 30)", reader);
        engine.execute("CREATE TABLE other (k INT)", reader);
        engine.execute("INSERT INTO other VALUES (1), (2), (3)", reader);
        engine.execute("CREATE TABLE sink (v INT)", reader);
        engine.execute("CREATE DYNAMIC TABLE dyn" + OPTIONS + "SELECT id, day, k, v FROM src", reader);
        engine.execute("CREATE FUNCTION hold_beside(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$"
            + " class H { public static int f(int x) throws Exception { "
            + "return dev.frostlake.features.DynamicTableQueryBesideWritesTest.hold(x); } } $$", reader);
        writer = engine.createSession();
        engine.execute("USE d.PUBLIC", writer);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    private void say(final String sql) {
        final ExecutionResult result = engine.execute(sql, writer);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    private Thread held(final String sql, final AtomicLong answer, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (answer == null) {
                        final ExecutionResult result = engine.execute(sql, reader);
                        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
                    } else {
                        answer.set(number(reader, sql));
                    }
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    /** Runs a statement that is held in the middle while the writer's statements run, and lets it end. */
    private long heldWhile(final String sql, final boolean query, final String... meanwhile)
            throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong answer = query ? new AtomicLong() : null;
        final Thread statement = held(sql, answer, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the statement is in the middle");
        for (final String written : meanwhile) {
            say(written);
        }
        assertTrue(statement.isAlive(), "the statement is still in the middle");
        release.countDown();
        statement.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        return query ? answer.get() : 0L;
    }

    @Test
    public void aWriteToTheBaseTableDoesNotMakeTheQueryRunAgain() throws InterruptedException {
        final long ranAgain = OptimisticRead.ranAgainCount();
        assertEquals(60L, heldWhile("SELECT SUM(hold_beside(v)) FROM dyn", true,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)", "UPDATE src SET v = v + 1 WHERE id = 1",
            "DELETE FROM src WHERE id = 2"));
        assertEquals(3, CALLS.get(), "the three rows of the refresh, read once");
        assertEquals(ranAgain, OptimisticRead.ranAgainCount());
        // The refresh brings what was written; the next query reads it.
        say("ALTER DYNAMIC TABLE dyn REFRESH");
        assertEquals(81L, number(writer, "SELECT SUM(v) FROM dyn"));
    }

    @Test
    public void aFilteredGroupedQueryThatRecordsItsStatisticsAfterItsRowsDoesNotRunAgain()
            throws InterruptedException {
        final long ranAgain = OptimisticRead.ranAgainCount();
        assertEquals(30L, heldWhile("SELECT MAX(hold_beside(v)) FROM (SELECT k, SUM(v) AS v FROM dyn"
            + " WHERE day >= '2026-01-01' GROUP BY k)", true, "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)"));
        assertEquals(2, CALLS.get(), "the two groups, read once");
        assertEquals(ranAgain, OptimisticRead.ranAgainCount());
    }

    @Test
    public void aRefreshPublishedMeanwhileMakesTheQueryRunAgain() throws InterruptedException {
        final long ranAgain = OptimisticRead.ranAgainCount();
        assertEquals(100L, heldWhile("SELECT SUM(hold_beside(v)) FROM dyn", true,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)", "ALTER DYNAMIC TABLE dyn REFRESH"));
        assertEquals(7, CALLS.get(), "three rows read, then the four of the new refresh");
        assertEquals(ranAgain + 1, OptimisticRead.ranAgainCount());
    }

    @Test
    public void aQueryOfTheBaseTablesOwnRowsStillRunsAgain() throws InterruptedException {
        final long ranAgain = OptimisticRead.ranAgainCount();
        assertEquals(100L, heldWhile("SELECT SUM(hold_beside(v)) FROM src", true,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)"));
        assertEquals(7, CALLS.get());
        assertEquals(ranAgain + 1, OptimisticRead.ranAgainCount());
    }

    @Test
    public void aQueryThatFirstReadsAnotherTableAfterTheBaseWasWrittenStands() throws InterruptedException {
        final long ranAgain = OptimisticRead.ranAgainCount();
        // Each row reads the other table once the function has answered: the first such read comes after the write.
        assertEquals(3L, heldWhile("SELECT COUNT(*) FROM (SELECT hold_beside(d.v) AS held, (SELECT COUNT(*) FROM other o"
            + " WHERE o.k <= d.id) AS seen FROM dyn d) WHERE held + seen > 0", true,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)"));
        assertEquals(ranAgain, OptimisticRead.ranAgainCount());
    }

    @Test
    public void aRefreshPublishedAfterThePlanAndBeforeTheRowsAreReadMakesTheQueryRunAgain()
            throws InterruptedException {
        final long ranAgain = OptimisticRead.ranAgainCount();
        // The derived table runs, and holds the query, before the dynamic table's rows are read; the plan was told
        // how many rows the refresh before holds.
        assertEquals(24L, heldWhile("SELECT SUM(o.k) FROM (SELECT hold_beside(k) AS k FROM other) o CROSS JOIN dyn", true,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)", "ALTER DYNAMIC TABLE dyn REFRESH"));
        assertEquals(ranAgain + 1, OptimisticRead.ranAgainCount());
    }

    @Test
    public void aRefreshOfTheDynamicTableBeneathDoesNotMakeTheQueryRunAgain() throws InterruptedException {
        say("CREATE DYNAMIC TABLE above" + OPTIONS + "SELECT id, v FROM dyn WHERE v > 10");
        final long ranAgain = OptimisticRead.ranAgainCount();
        assertEquals(50L, heldWhile("SELECT SUM(hold_beside(v)) FROM above", true,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)", "ALTER DYNAMIC TABLE dyn REFRESH"));
        assertEquals(2, CALLS.get());
        assertEquals(ranAgain, OptimisticRead.ranAgainCount());
    }

    @Test
    public void aStatementThatWritesFromTheDynamicTableIsComputedOnceWhereTheBaseWasWritten()
            throws InterruptedException {
        heldWhile("INSERT INTO sink SELECT hold_beside(v) FROM dyn", false,
            "INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)");
        assertEquals(3, CALLS.get(), "the three rows of the refresh, read once");
        assertEquals(60L, number(writer, "SELECT SUM(v) FROM sink"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT id, v + 1 AS w, day FROM src WHERE day >= '2026-01-02'",
        "SELECT k, COUNT(*) AS n, SUM(v) AS s, MAX(day) AS d FROM src GROUP BY k HAVING COUNT(*) > 0",
        "SELECT id, ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC) AS r FROM src QUALIFY r = 1",
        "SELECT s.id, o.k AS o FROM src s LEFT JOIN other o ON o.k = s.id",
        "SELECT id FROM src WHERE id IN (SELECT k FROM other) UNION ALL SELECT k FROM other",
        "SELECT id, id NOT IN (SELECT k FROM other) AS out_of FROM src",
        "SELECT id FROM src s WHERE EXISTS (SELECT 1 FROM other o WHERE o.k = s.id)",
        "SELECT id, (SELECT MAX(o.k) FROM other o WHERE o.k <= s.id) AS below FROM src s",
        "SELECT id, (SELECT MAX(k) FROM other) AS most FROM src",
        "WITH c AS (SELECT k, MIN(v) AS v FROM src GROUP BY k) SELECT DISTINCT c.k, c.v FROM c",
        "SELECT id FROM src_seen",
        "SELECT id, v FROM dyn"})
    public void aQueryReadsNoTableBeneathTheDynamicTable(final String body) {
        say("CREATE VIEW src_seen AS SELECT id, v FROM src WHERE v > 0");
        say("CREATE DYNAMIC TABLE upper_dyn TARGET_LAG = '1 hour' WAREHOUSE = w AS " + body);
        for (final String query : new String[] {"SELECT * FROM upper_dyn", "SELECT COUNT(*) FROM upper_dyn",
            "SELECT DISTINCT SYSTEM$TYPEOF($1) FROM upper_dyn WHERE $1 IS NOT NULL",
            "SELECT * FROM upper_dyn AT(OFFSET => 0)",
            "SELECT * FROM upper_dyn CHANGES(INFORMATION => DEFAULT) AT(OFFSET => 0)"}) {
            assertReadsTheDynamicTableAlone(query, "UPPER_DYN", body);
        }
    }

    @Test
    public void aStreamOnTheDynamicTableReadsNoTableBeneathIt() {
        say("CREATE STREAM dyn_s ON DYNAMIC TABLE dyn");
        say("INSERT INTO src VALUES (4, '2027-06-01', 'c', 40)");
        say("ALTER DYNAMIC TABLE dyn REFRESH");
        assertReadsTheDynamicTableAlone("SELECT id, v FROM dyn_s", "DYN", "src");
    }

    /** Runs a query on the calling thread, which keeps what it reads: the dynamic table, and no stored table's rows. */
    private void assertReadsTheDynamicTableAlone(final String query, final String dynamicTable, final String body) {
        final DatabaseEngine embedded = engine.getEngine();
        embedded.execute("USE d.PUBLIC");
        StatementReadSet.begin();
        try {
            assertTrue(embedded.execute(query).isSuccess(), query);
            boolean readsTheDynamicTable = false;
            for (final RowsLocked read : StatementReadSet.tablesRead()) {
                assertFalse(read instanceof TableStorage, query + " over " + body);
                readsTheDynamicTable |= read instanceof DynamicTable
                    && dynamicTable.equals(((DynamicTable) read).getName());
            }
            assertTrue(readsTheDynamicTable, query + " over " + body);
        } finally {
            StatementReadSet.end();
        }
    }

    @Test
    public void aQueryRefusedWithoutWhatTheTablesHoldIsPlannedWithIt() {
        // The generator's bound is a constant only where the rows beneath may be counted.
        say("CREATE DYNAMIC TABLE counted TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = FULL AS"
            + " SELECT SEQ4() AS n FROM TABLE(GENERATOR(ROWCOUNT => (SELECT COUNT(*) FROM other)))");
        final DatabaseEngine embedded = engine.getEngine();
        embedded.execute("USE d.PUBLIC");
        StatementReadSet.begin();
        try {
            assertEquals(3, embedded.executeQuery("SELECT * FROM counted").getRows().size());
            assertEquals(2, StatementReadSet.tablesRead().size(), "the dynamic table, and the table its bound counts");
        } finally {
            StatementReadSet.end();
        }
    }

    @Test
    public void rowsAsWideAsAnotherTableDefinitionAreComputedByTheWholeQuery() {
        say("CREATE DYNAMIC TABLE wide" + OPTIONS + "WITH c AS (SELECT * FROM other) SELECT * FROM c");
        assertEquals(6L, number(reader, "SELECT SUM(k) FROM wide"));
        say("ALTER TABLE other ADD COLUMN w INT DEFAULT 5");
        // The refresh's rows are narrower than the query answers now: it is run, its CTE computed.
        assertEquals(6L, number(reader, "SELECT SUM(k) FROM wide"));
        assertEquals(15L, number(reader, "SELECT SUM(w) FROM wide"));
    }
}
