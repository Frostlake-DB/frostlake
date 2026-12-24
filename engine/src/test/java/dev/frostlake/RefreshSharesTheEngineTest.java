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
package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.metastore.model.DynamicTable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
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
 * A refresh of a dynamic table sent for itself, and the schedule's, share the engine where sessions compute their
 * statements beside each other ({@code concurrency.parallelWrites}): a refresh that follows the change of its one
 * input looks sharing the data, computes holding nothing and publishes holding the rows of the dynamic table and
 * of the streams on it. So a query another session is in the middle of does not keep the refresh waiting unless it
 * holds the dynamic table's rows, and no statement that arrives while the refresh waits for those rows waits for
 * the refresh. The query is held in the middle by a function it calls: it holds the data for a function that may
 * act outside the engine, and reads without holding it for one declared IMMUTABLE.
 */
public class RefreshSharesTheEngineTest {

    private static final long PATIENCE_SECONDS = 120;
    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = w REFRESH_MODE = INCREMENTAL AS ";
    private static final String DOUBLED_SUM = "SELECT SUM(v2) FROM doubled";

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;
    private static final AtomicInteger CALLS = new AtomicInteger();

    private ConcurrentDatabaseEngine engine;
    private SessionContext reader;
    private SessionContext writer;

    /** What the held query calls: its first call stays here until the test lets it go on. */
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
        engine.execute("CREATE TABLE read_t (k INT)", reader);
        engine.execute("INSERT INTO read_t VALUES (1), (2), (3)", reader);
        engine.execute("CREATE TABLE tracked (k INT)", reader);
        engine.execute("CREATE STREAM tracked_s ON TABLE tracked", reader);
        engine.execute("CREATE TABLE src (id INT, k VARCHAR, v INT)", reader);
        engine.execute("INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)", reader);
        engine.execute("CREATE DYNAMIC TABLE doubled" + OPTIONS + "SELECT id, v * 2 AS v2 FROM src", reader);
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER()"
            + " OVER (PARTITION BY k ORDER BY id DESC)", reader);
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.RefreshSharesTheEngineTest.hold(x); } } $$", reader);
        // Declared IMMUTABLE, it is taken at its word: its statement reads and computes beside the others.
        engine.execute("CREATE FUNCTION hold_beside(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$"
            + " class H { public static int f(int x) throws Exception { "
            + "return dev.frostlake.RefreshSharesTheEngineTest.hold(x); } } $$", reader);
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

    private DynamicTable table(final String name) {
        return engine.getEngine().getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable(name);
    }

    private void sweep() {
        engine.getEngine().getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(2)));
    }

    private Thread heldQuery(final String sql, final AtomicLong answer, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answer.set(number(reader, sql));
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    private void assertTablesEqualTheirQueries() {
        assertEquals(number(writer, "SELECT HASH_AGG(id, v * 2) FROM src"),
            number(writer, "SELECT HASH_AGG(id, v2) FROM doubled"));
        assertEquals(number(writer, "SELECT HASH_AGG(id, k, v) FROM (SELECT id, k, v FROM src QUALIFY 1 ="
            + " ROW_NUMBER() OVER (PARTITION BY k ORDER BY id DESC))"),
            number(writer, "SELECT HASH_AGG(id, k, v) FROM latest"));
    }

    @Test
    public void refreshesRunBesideAQueryThatHoldsTheDataOverAnotherTable() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = heldQuery("SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) FROM read_t", held,
            failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final long unnamed = EngineDataLock.unnamedReads();
        // Each of these asked for the engine alone, and waited for the query to end.
        say("INSERT INTO src VALUES (4, 'b', 40), (5, 'c', 50)");
        long takes = EngineDataLock.rowTakes();
        say("ALTER DYNAMIC TABLE doubled REFRESH");
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the publication held the table's rows, not all data");
        assertEquals(300L, number(writer, DOUBLED_SUM));
        // One that finds nothing new publishes that it looked.
        say("ALTER DYNAMIC TABLE doubled REFRESH");
        assertEquals(300L, number(writer, DOUBLED_SUM));
        say("ALTER DYNAMIC TABLE latest REFRESH");
        say("INSERT INTO src VALUES (6, 'a', 60)");
        // The schedule's round refreshes both.
        takes = EngineDataLock.rowTakes();
        sweep();
        assertEquals(takes + 2, EngineDataLock.rowTakes(), "each scheduled refresh held its table's rows");
        assertEquals(420L, number(writer, DOUBLED_SUM));
        assertEquals(3L, number(writer, "SELECT COUNT(*) FROM latest"));
        assertTablesEqualTheirQueries();
        assertTrue(query.isAlive(), "the query is still in the middle");
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no publication read rows it had not named");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
    }

    @Test
    public void aPublicationWaitsForAQueryThatHoldsTheTablesRowsAndKeepsNoLaterStatementWaiting()
            throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        say("INSERT INTO src VALUES (4, 'b', 40)");
        final Thread query = heldQuery("SELECT SUM(hold(v2)) + (SELECT COUNT(*) FROM tracked_s) FROM doubled", held,
            failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final Thread refresh = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    say("ALTER DYNAMIC TABLE doubled REFRESH");
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        refresh.start();
        final DynamicTable doubled = table("DOUBLED");
        final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!doubled.rowsLock().hasQueuedThreads() && System.nanoTime() < patience) {
            Thread.sleep(5);
        }
        assertTrue(doubled.rowsLock().hasQueuedThreads(), "the publication waits for the rows the query reads");

        // Statements that arrive while it waits: none of them waits for it.
        final SessionContext later = engine.createSession();
        engine.execute("USE d.PUBLIC", later);
        assertEquals(3L, number(later, "SELECT COUNT(*) FROM read_t"));
        assertEquals(3L, number(later, "SELECT COUNT(*) + (SELECT COUNT(*) FROM tracked_s) FROM read_t"));
        assertEquals(120L, number(later, DOUBLED_SUM), "the table as it stands: the refresh is not published");
        assertTrue(engine.execute("INSERT INTO read_t VALUES (4)", later).isSuccess());
        assertTrue(engine.execute("ALTER DYNAMIC TABLE latest REFRESH", later).isSuccess());
        assertEquals(4L, number(later, "SELECT MAX(id) FROM latest"), "another table's refresh is published");
        assertTrue(query.isAlive(), "the query is still in the middle");
        assertTrue(refresh.isAlive(), "the refresh still waits");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        refresh.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(120L, held.get(), "the query read the table as it stood");
        assertEquals(200L, number(writer, DOUBLED_SUM));
        assertTablesEqualTheirQueries();
    }

    @Test
    public void aQueryThatReadWithoutTheDataReadsAgainWhereARefreshWasPublishedMeanwhile()
            throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        // Written before the query begins: what the query finds moved is the dynamic table, not its input.
        say("INSERT INTO src VALUES (4, 'b', 40)");
        final Thread query = heldQuery("SELECT SUM(hold_beside(v2)) FROM doubled", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        say("ALTER DYNAMIC TABLE doubled REFRESH");
        assertEquals(200L, number(writer, DOUBLED_SUM));
        assertTrue(query.isAlive(), "the query is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(200L, held.get(), "the query answers by the table as the refresh left it");
        assertEquals(7, CALLS.get(), "three rows read, then the four read again");
    }

    @Test
    public void aQueryThatReadWithoutTheDataStandsWhereAnotherTableWasRefreshedMeanwhile()
            throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        say("INSERT INTO src VALUES (4, 'b', 40)");
        final Thread query = heldQuery("SELECT SUM(hold_beside(v2)) FROM doubled", held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        say("INSERT INTO read_t VALUES (4)");
        say("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals(4L, number(writer, "SELECT MAX(id) FROM latest"));
        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(120L, held.get());
        assertEquals(3, CALLS.get(), "the query ran once");
    }

    @Test
    public void aPublicationHoldsTheStreamsOnTheTableWithItsRows() {
        say("CREATE STREAM doubled_s ON DYNAMIC TABLE doubled");
        say("INSERT INTO src VALUES (4, 'b', 40), (5, 'c', 50)");
        final long takes = EngineDataLock.rowTakes();
        final long unnamed = EngineDataLock.unnamedReads();
        say("ALTER DYNAMIC TABLE doubled REFRESH");
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the table's rows and the stream's records, not all");
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "the publication read no rows it had not named");
        assertEquals(2L, number(writer, "SELECT COUNT(*) FROM doubled_s"));
        say("CREATE TABLE taken (id INT, v2 INT)");
        say("INSERT INTO taken SELECT id, v2 FROM doubled_s");
        assertEquals(0L, number(writer, "SELECT COUNT(*) FROM doubled_s"), "the stream moved on");
        say("INSERT INTO src VALUES (6, 'a', 60)");
        sweep();
        assertEquals(1L, number(writer, "SELECT COUNT(*) FROM doubled_s"));
        assertTablesEqualTheirQueries();
    }

    @Test
    public void aTableThatReadsTwoRelationsIsRefreshedHoldingAllOfTheData() {
        say("CREATE DYNAMIC TABLE joined" + OPTIONS + "SELECT s.id, r.k FROM src s JOIN read_t r ON s.id = r.k");
        say("INSERT INTO src VALUES (4, 'b', 40)");
        say("INSERT INTO read_t VALUES (4)");
        final long takes = EngineDataLock.rowTakes();
        say("ALTER DYNAMIC TABLE joined REFRESH");
        assertEquals(takes, EngineDataLock.rowTakes(), "no table's rows alone: all of the data");
        assertEquals(4L, number(writer, "SELECT COUNT(*) FROM joined"));
        // A table that reads it is refreshed with it.
        say("CREATE DYNAMIC TABLE over_joined" + OPTIONS + "SELECT id, k FROM joined");
        say("INSERT INTO src VALUES (5, 'c', 50)");
        say("INSERT INTO read_t VALUES (5)");
        say("ALTER DYNAMIC TABLE over_joined REFRESH");
        assertEquals(5L, number(writer, "SELECT COUNT(*) FROM over_joined"));
        assertFalse(table("OVER_JOINED").getLastRefreshedTime().isBefore(table("JOINED").getLastRefreshedTime()));
    }
}
