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
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A DML statement a session sends for itself applies the changes it computed - or, in an open transaction, settles
 * what its transaction holds - and a COMMIT or a ROLLBACK sent for itself ends its transaction, holding the rows of
 * the tables changed, and of the streams that record them, and no more of the data
 * ({@code concurrency.parallelWrites}): a query another session is in the middle of, holding the data still while
 * it reads another table, does not keep it waiting - while one that reads its table does. The query is held in
 * the middle by a function it calls, and holds the data because it reads a stream as well.
 */
public class LoneStatementRowsHeldTest {

    private static final long PATIENCE_SECONDS = 120;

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
        engine.execute("CREATE TABLE read_t (k INT)", reader);
        engine.execute("INSERT INTO read_t VALUES (1), (2), (3)", reader);
        engine.execute("CREATE TABLE other_t (k INT)", reader);
        engine.execute("CREATE TABLE tracked (k INT)", reader);
        engine.execute("CREATE STREAM tracked_s ON TABLE tracked", reader);
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.LoneStatementRowsHeldTest.hold(x); } } $$", reader);
        // Declared IMMUTABLE, it is taken at its word: its statement reads and computes beside the others.
        engine.execute("CREATE FUNCTION hold_beside(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$"
            + " class H { public static int f(int x) throws Exception { "
            + "return dev.frostlake.LoneStatementRowsHeldTest.hold(x); } } $$", reader);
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

    @Test
    public void aStatementAppliesBesideAQueryThatHoldsTheDataOverAnotherTable() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong answer = new AtomicLong();
        final Thread query = held("SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) FROM read_t", answer,
            failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final long takes = EngineDataLock.rowTakes();
        final long unnamed = EngineDataLock.unnamedReads();
        // Each of these took all of the data alone, and waited for the query to end.
        say("INSERT INTO other_t VALUES (1), (2)");
        say("INSERT INTO other_t SELECT k + 10 FROM other_t");
        say("UPDATE other_t SET k = k + 100 WHERE k > 10");
        say("DELETE FROM other_t WHERE k = 111");
        say("MERGE INTO other_t t USING (SELECT 2 AS k) s ON t.k = s.k WHEN MATCHED THEN UPDATE SET k = 20"
            + " WHEN NOT MATCHED THEN INSERT VALUES (s.k)");
        assertTrue(query.isAlive(), "the query is still in the middle");
        assertEquals(takes + 5, EngineDataLock.rowTakes(), "each statement held its table's rows");
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, answer.get());
        assertEquals(133L, number(writer, "SELECT SUM(k) FROM other_t"));
    }

    @Test
    public void theStatementsOfAnOpenTransactionAndItsEndHoldTheirTablesRows() throws InterruptedException {
        // The transactions begin before the query does: a BEGIN takes the engine alone.
        final SessionContext second = engine.createSession();
        engine.execute("USE d.PUBLIC", second);
        say("BEGIN");
        assertTrue(engine.execute("BEGIN", second).isSuccess());
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong answer = new AtomicLong();
        final Thread query = held("SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) FROM read_t", answer,
            failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final long takes = EngineDataLock.rowTakes();
        final long unnamed = EngineDataLock.unnamedReads();
        // Each of these took all of the data alone, and waited for the query to end.
        say("INSERT INTO other_t VALUES (1), (2)");
        say("UPDATE other_t SET k = k + 10");
        final SessionContext looking = engine.createSession();
        engine.execute("USE d.PUBLIC", looking);
        assertEquals(0L, number(looking, "SELECT COUNT(*) FROM other_t"), "nothing of it is committed");
        say("COMMIT");
        assertEquals(23L, number(looking, "SELECT SUM(k) FROM other_t"));
        assertTrue(engine.execute("DELETE FROM other_t WHERE k = 11", second).isSuccess());
        assertTrue(engine.execute("ROLLBACK", second).isSuccess());
        assertEquals(23L, number(looking, "SELECT SUM(k) FROM other_t"));
        assertTrue(query.isAlive(), "the query is still in the middle");
        assertEquals(takes + 5, EngineDataLock.rowTakes(),
            "three statements, a COMMIT and a ROLLBACK, each holding the table's rows");
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, answer.get());
    }

    @Test
    public void theEndOfATransactionWaitsForAQueryThatHoldsTheDataOverItsTable() throws InterruptedException {
        say("BEGIN");
        say("INSERT INTO read_t VALUES (100)");
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong answer = new AtomicLong();
        final Thread query = held("SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) FROM read_t", answer,
            failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final Thread commit = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    say("COMMIT");
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        commit.start();
        final TableStorage read = engine.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.READ_T");
        final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!read.rowsLock().hasQueuedThreads() && System.nanoTime() < patience) {
            Thread.sleep(5);
        }
        assertTrue(read.rowsLock().hasQueuedThreads(), "the COMMIT waits for the rows the query reads");
        // A statement that arrives while it waits, and writes another table, waits for neither.
        final SessionContext later = engine.createSession();
        engine.execute("USE d.PUBLIC", later);
        assertTrue(engine.execute("INSERT INTO other_t VALUES (7)", later).isSuccess());
        assertTrue(query.isAlive(), "the query is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        commit.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, answer.get(), "the query read the table as it stood: the row was not committed");
        assertEquals(4L, number(writer, "SELECT COUNT(*) FROM read_t"));
    }

    @Test
    public void aStatementWaitsForAQueryThatHoldsTheDataOverItsTable() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong answer = new AtomicLong();
        final Thread query = held("SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) FROM read_t", answer,
            failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final Thread change = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    say("INSERT INTO read_t VALUES (100)");
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        change.start();
        final TableStorage read = engine.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.READ_T");
        final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!read.rowsLock().hasQueuedThreads() && System.nanoTime() < patience) {
            Thread.sleep(5);
        }
        assertTrue(read.rowsLock().hasQueuedThreads(), "the INSERT waits for the rows the query reads");
        // A statement that arrives while it waits, and reads or writes another table, waits for neither.
        final SessionContext later = engine.createSession();
        engine.execute("USE d.PUBLIC", later);
        assertTrue(engine.execute("INSERT INTO other_t VALUES (7)", later).isSuccess());
        assertEquals(1L, number(later, "SELECT COUNT(*) + (SELECT COUNT(*) FROM tracked_s) FROM other_t"));
        assertTrue(query.isAlive(), "the query is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        change.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, answer.get(), "the query read the table as it stood");
        assertEquals(4L, number(writer, "SELECT COUNT(*) FROM read_t"));
    }

    @Test
    public void aStatementWhoseSourceIsWrittenWhileItComputesComputesAgain() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread insert = held("INSERT INTO other_t SELECT hold_beside(k) FROM read_t", null, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the statement is in the middle");

        say("INSERT INTO read_t VALUES (4)");
        say("INSERT INTO other_t VALUES (50)");
        release.countDown();
        insert.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        // As a statement sent after the two: the four rows of its source, beside the row written meanwhile.
        assertEquals(60L, number(writer, "SELECT SUM(k) FROM other_t"));
        assertEquals(5L, number(writer, "SELECT COUNT(*) FROM other_t"));
        assertEquals(7, CALLS.get(), "three rows computed, then the four computed again");
    }

    @Test
    public void aStatementWhoseTargetAloneIsWrittenWhileItComputesStands() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread insert = held("INSERT INTO other_t SELECT hold_beside(k) FROM read_t", null, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the statement is in the middle");

        say("INSERT INTO other_t VALUES (50)");
        release.countDown();
        insert.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(56L, number(writer, "SELECT SUM(k) FROM other_t"));
        assertEquals(3, CALLS.get(), "the statement computed once");
    }

    @Test
    public void aTableAStreamRecordsIsChangedHoldingTheStreamWithIt() {
        final long takes = EngineDataLock.rowTakes();
        final long unnamed = EngineDataLock.unnamedReads();
        say("INSERT INTO tracked VALUES (1), (2)");
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the table's rows and the stream's records, not all");
        assertEquals(2L, number(writer, "SELECT COUNT(*) FROM tracked_s"));
        say("INSERT INTO other_t SELECT k FROM tracked_s");
        assertEquals(takes + 2, EngineDataLock.rowTakes(), "the stream and the table written, not all of the data");
        assertEquals(0L, number(writer, "SELECT COUNT(*) FROM tracked_s"), "the stream moved on");
        assertEquals(2L, number(writer, "SELECT COUNT(*) FROM other_t"));
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");
    }
}
