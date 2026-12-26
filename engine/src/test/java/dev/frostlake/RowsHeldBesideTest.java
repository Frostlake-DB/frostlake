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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement of a block that applies the changes it computed holds the rows of the tables it changes and no more
 * of the data ({@code concurrency.parallelWrites}): a query another session is in the middle of, holding the data
 * still while it reads another table, does not keep it waiting - while one that reads its table does. The query is
 * held in the middle by a function it calls, and holds the data because it reads a stream as well.
 */
public class RowsHeldBesideTest {

    private static final long PATIENCE_SECONDS = 120;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private SessionContext reader;
    private SessionContext writer;

    /** What the held query calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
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
            + "return dev.frostlake.RowsHeldBesideTest.hold(x); } } $$", reader);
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

    private Thread heldQuery(final AtomicLong answer, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answer.set(number(reader,
                        "SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) FROM read_t"));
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
        final AtomicLong held = new AtomicLong();
        final Thread query = heldQuery(held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final long takes = EngineDataLock.rowTakes();
        // Each of these took all of the data alone, and waited for the query to end.
        engine.execute("BEGIN INSERT INTO other_t VALUES (1), (2); END", writer);
        engine.execute("BEGIN UPDATE other_t SET k = k + 10; DELETE FROM other_t WHERE k = 11; END", writer);
        engine.execute("BEGIN BEGIN TRANSACTION; INSERT INTO other_t VALUES (5); COMMIT; END", writer);
        assertTrue(query.isAlive(), "the query is still in the middle");
        assertTrue(EngineDataLock.rowTakes() >= takes + 4, "each statement held its table's rows");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get());
        assertEquals(2L, number(writer, "SELECT COUNT(*) FROM other_t"));
    }

    @Test
    public void aStatementWaitsForAQueryThatHoldsTheDataOverItsTable() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        final Thread query = heldQuery(held, failed);
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final Thread change = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("BEGIN INSERT INTO read_t VALUES (100); END", writer);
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
        assertTrue(query.isAlive(), "the query is still in the middle");

        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        change.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(6L, held.get(), "the query read the table as it stood");
        assertEquals(4L, number(writer, "SELECT COUNT(*) FROM read_t"));
    }

    @Test
    public void aTableAStreamRecordsIsChangedHoldingTheStreamWithIt() {
        final long takes = EngineDataLock.rowTakes();
        engine.execute("BEGIN INSERT INTO tracked VALUES (1), (2); END", writer);
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the table's rows and the stream's records, not all");
        assertEquals(2L, number(writer, "SELECT COUNT(*) FROM tracked_s"));
    }

    @Test
    public void aStreamIsConsumedHoldingItAndTheTableWritten() {
        final long unnamed = EngineDataLock.unnamedReads();
        engine.execute("BEGIN INSERT INTO tracked VALUES (1), (2), (3); END", writer);
        final long takes = EngineDataLock.rowTakes();
        engine.execute("BEGIN INSERT INTO other_t SELECT k FROM tracked_s; END", writer);
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the stream and the table written, not all of the data");
        assertEquals(0L, number(writer, "SELECT COUNT(*) FROM tracked_s"), "the stream moved on");
        assertEquals(3L, number(writer, "SELECT COUNT(*) FROM other_t"));
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no statement read rows it had not named");
    }

    @Test
    public void aTableIsEmptiedHoldingItsRowsAndItsLoadHistory() {
        engine.execute("BEGIN INSERT INTO other_t VALUES (1), (2); END", writer);
        long takes = EngineDataLock.rowTakes();
        engine.execute("BEGIN TRUNCATE TABLE other_t; END", writer);
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the TRUNCATE held its table's rows");
        assertEquals(0L, number(writer, "SELECT COUNT(*) FROM other_t"));
        takes = EngineDataLock.rowTakes();
        engine.execute("BEGIN INSERT OVERWRITE INTO other_t SELECT k FROM read_t; END", writer);
        assertEquals(takes + 1, EngineDataLock.rowTakes(), "the INSERT OVERWRITE held its table's rows");
        assertEquals(3L, number(writer, "SELECT COUNT(*) FROM other_t"));
    }

    @Test
    public void aTransactionThatEmptiedTwoTablesEndsHoldingAllOfTheData() {
        engine.execute("CREATE TABLE second_t (k INT)", writer);
        engine.execute("BEGIN INSERT INTO other_t VALUES (1); INSERT INTO second_t VALUES (2); END", writer);
        final long takes = EngineDataLock.rowTakes();
        engine.execute("BEGIN BEGIN TRANSACTION; INSERT INTO other_t VALUES (1); INSERT INTO second_t VALUES (2); "
            + "COMMIT; END", writer);
        final long plain = EngineDataLock.rowTakes() - takes;
        engine.execute("BEGIN BEGIN TRANSACTION; TRUNCATE TABLE other_t; TRUNCATE TABLE second_t; COMMIT; END",
            writer);
        assertEquals(0L, number(writer, "SELECT (SELECT COUNT(*) FROM other_t) + (SELECT COUNT(*) FROM second_t)"));
        // The first TRUNCATE holds rows; the second and the COMMIT find two histories to forget, and take all.
        assertEquals(1L, EngineDataLock.rowTakes() - takes - plain, "one statement of the three held rows only");
        assertTrue(plain == 3L, "two INSERTs and their COMMIT held rows only, counted " + plain);
    }

    @Test
    public void aStatementWaitsForAQueryThatHoldsTheDataOverItsStream() throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong held = new AtomicLong();
        // The query reads the stream first, then stays in the middle of the table.
        final Thread query = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    held.set(number(reader, "DECLARE n INT; m INT; BEGIN SELECT COUNT(*) INTO :n FROM tracked_s; "
                        + "SELECT SUM(hold(k)) + (SELECT COUNT(*) FROM tracked_s) INTO :m FROM read_t; "
                        + "RETURN n * 100 + m; END"));
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        query.start();
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is in the middle");

        final Thread change = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("BEGIN INSERT INTO tracked VALUES (7); END", writer);
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        change.start();
        change.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        release.countDown();
        query.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        // Whichever went first, the statement in the middle read the stream once: with the row or without it.
        assertTrue(held.get() == 6L || held.get() == 7L || held.get() == 107L, "read " + held.get());
        assertEquals(1L, number(writer, "SELECT COUNT(*) FROM tracked_s"));
    }

    @Test
    public void aCommitSharesTheRowsItJudgesForeignKeysBy() {
        engine.execute("CREATE HYBRID TABLE p (id INT PRIMARY KEY)", writer);
        engine.execute("CREATE HYBRID TABLE c (id INT PRIMARY KEY, pid INT REFERENCES p (id))", writer);
        engine.execute("BEGIN INSERT INTO p VALUES (1), (2); END", writer);
        final long takes = EngineDataLock.rowTakes();
        final long unnamed = EngineDataLock.unnamedReads();
        engine.execute("BEGIN BEGIN TRANSACTION; INSERT INTO c VALUES (1, 1); COMMIT; END", writer);
        engine.execute("BEGIN BEGIN TRANSACTION; DELETE FROM p WHERE id = 2; COMMIT; END", writer);
        engine.execute("BEGIN INSERT INTO c VALUES (2, 1); UPDATE p SET id = 3 WHERE id = 9; END", writer);
        assertTrue(EngineDataLock.rowTakes() >= takes + 6, "each statement and each COMMIT held rows, not all");
        assertEquals(unnamed, EngineDataLock.unnamedReads(), "no COMMIT read rows it had not named");
        assertEquals(1L, number(writer, "SELECT COUNT(*) FROM p"));
        assertEquals(2L, number(writer, "SELECT COUNT(*) FROM c"));
    }

    @Test
    public void ofAChildInsertedAndItsParentDeletedAtOnceOneIsRefused() throws InterruptedException {
        final int rounds = 200;
        engine.execute("CREATE HYBRID TABLE p (id INT PRIMARY KEY)", writer);
        engine.execute("CREATE HYBRID TABLE c (id INT PRIMARY KEY, pid INT REFERENCES p (id))", writer);
        engine.execute("INSERT INTO p SELECT ROW_NUMBER() OVER (ORDER BY 1) FROM TABLE(GENERATOR(ROWCOUNT => "
            + rounds + "))", writer);
        final String refusal = "Foreign key constraint \"SYS_INDEX_C_FOREIGN_KEY_PID_P_ID\" was violated.";
        final CyclicBarrier begin = new CyclicBarrier(2);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong refused = new AtomicLong();
        final Thread[] sessions = new Thread[2];
        for (int s = 0; s < sessions.length; s++) {
            final SessionContext session = s == 0 ? reader : writer;
            final String change = s == 0 ? "INSERT INTO c VALUES (%1$d, %1$d)" : "DELETE FROM p WHERE id = %1$d";
            sessions[s] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        for (int i = 1; i <= rounds; i++) {
                            begin.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
                            final String answer = String.valueOf(engine.executeQuery("BEGIN BEGIN TRANSACTION; "
                                + String.format(change, i) + "; COMMIT; RETURN 'done'; "
                                + "EXCEPTION WHEN OTHER THEN LET why := SQLERRM; ROLLBACK; RETURN why; END", session)
                                .getRows().get(0).getValue(0));
                            if (answer.contains(refusal) || answer.contains("Failed to commit transaction")) {
                                refused.incrementAndGet();
                            } else {
                                assertEquals("done", answer);
                            }
                        }
                    } catch (final Throwable e) {
                        failed.compareAndSet(null, e);
                        begin.reset();
                    }
                }
            });
            sessions[s].start();
        }
        for (final Thread session : sessions) {
            session.join();
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(0L, number(writer, "SELECT COUNT(*) FROM c WHERE pid NOT IN (SELECT id FROM p)"), "no orphan");
        assertEquals(rounds, refused.get(), "one of the two was refused each round");
        assertEquals(number(writer, "SELECT COUNT(*) FROM c"), number(writer, "SELECT COUNT(*) FROM p"));
    }
}
