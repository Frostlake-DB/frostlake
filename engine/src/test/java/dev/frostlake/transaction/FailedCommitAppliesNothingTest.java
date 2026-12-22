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

package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A COMMIT applies everything its transaction did or nothing of it: one that is refused - another session committed a
 * hybrid table's key first - leaves every table, the streams over them, the load history and what a restart brings back
 * as they were, whichever way sessions share the engine. No reader keeps what it reads of the tables before the COMMIT
 * is complete.
 */
public class FailedCommitAppliesNothingTest {

    private static final String REFUSED = "Failed to commit transaction";
    private static final String NONE_LOADED = "Copy executed with 0 files processed.";
    private static final String T_ROWS = "SELECT LISTAGG(x, ',') WITHIN GROUP (ORDER BY x) FROM t";

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> engines = new ArrayList<ConcurrentDatabaseEngine>();
    private ConcurrentDatabaseEngine engine;
    private SessionContext a;
    private SessionContext b;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine started : engines) {
            started.shutdown();
        }
    }

    private ConcurrentDatabaseEngine start(final boolean parallel, final boolean logged) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallel));
        if (logged) {
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        }
        final ConcurrentDatabaseEngine started = new ConcurrentDatabaseEngine(config);
        engines.add(started);
        return started;
    }

    /** Two sessions over t (1, 2), the empty a0 and z9, a stream on t, and the hybrid table h, empty. */
    private void prepare(final boolean parallel, final boolean logged) {
        engine = start(parallel, logged);
        a = engine.createSession();
        b = engine.createSession();
        run(a, "CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE TABLE t (x INT)", "INSERT INTO t VALUES (1), (2)",
            "CREATE TABLE a0 (x INT)", "CREATE TABLE z9 (x INT)", "CREATE STREAM s ON TABLE t",
            "CREATE HYBRID TABLE h (id INT PRIMARY KEY, v INT)");
        run(b, "USE SCHEMA d.PUBLIC");
    }

    private String run(final SessionContext session, final String... statements) {
        return run(engine, session, statements);
    }

    /** A session's statements, answering the last one's first cells joined. */
    private static String run(final ConcurrentDatabaseEngine on, final SessionContext session,
                              final String... statements) {
        final StringBuilder last = new StringBuilder();
        for (final String statement : statements) {
            last.setLength(0);
            for (final Row row : on.executeQuery(statement, session).getRows()) {
                last.append(last.length() > 0 ? " | " : "").append(row.getValue(0));
            }
        }
        return last.toString();
    }

    private RuntimeException refused(final SessionContext session, final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql, session);
            }
        });
    }

    /** Session a changes every table and takes key 1 of h, which session b commits first. */
    private void writeEverywhere() {
        run(a, "BEGIN", "UPDATE t SET x = x * 10", "INSERT INTO t VALUES (99)", "INSERT INTO a0 VALUES (1)",
            "INSERT INTO z9 VALUES (1)", "DELETE FROM t WHERE x = 20", "INSERT INTO h VALUES (1, 1)");
        run(b, "INSERT INTO h VALUES (1, 2)");
    }

    private void requireUntouched(final ConcurrentDatabaseEngine on, final SessionContext session) {
        assertEquals("1,2", run(on, session, T_ROWS));
        assertEquals("0", run(on, session, "SELECT COUNT(*) FROM a0"));
        assertEquals("0", run(on, session, "SELECT COUNT(*) FROM z9"));
        assertEquals("1=2", run(on, session, "SELECT id || '=' || v FROM h"));
        assertEquals("0", run(on, session, "SELECT COUNT(*) FROM s"));
        assertEquals("false", run(on, session, "SELECT SYSTEM$STREAM_HAS_DATA('s')"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefusedCommitLeavesEveryTableAndStream(final boolean parallel) {
        prepare(parallel, false);
        writeEverywhere();

        final RuntimeException refusal = refused(a, "COMMIT");

        assertEquals(REFUSED, refusal.getMessage());
        assertEquals("Primary key already exists", refusal.getCause().getMessage());
        requireUntouched(engine, a);
        requireUntouched(engine, b);
        assertEquals("1", run(a, "SELECT IFF(CURRENT_TRANSACTION() IS NULL, 1, 0)"), "the transaction is over");
        run(a, "ROLLBACK");
        requireUntouched(engine, b);
        // What it held is let go: another session writes the tables, and the stream lists that alone.
        run(b, "UPDATE t SET x = 3 WHERE x = 2");
        assertEquals("1,3", run(a, T_ROWS));
        assertEquals("2", run(a, "SELECT COUNT(*) FROM s"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRestartFromTheLogBringsNothingOfItBack(final boolean parallel) {
        prepare(parallel, true);
        writeEverywhere();
        assertEquals(REFUSED, refused(a, "COMMIT").getMessage());
        run(a, "INSERT INTO a0 VALUES (7)", "DELETE FROM a0");
        // The process ends here.
        final ConcurrentDatabaseEngine restarted = start(parallel, true);
        assertTrue(restarted.getEngine().getWalReplayFailures().isEmpty(),
            String.valueOf(restarted.getEngine().getWalReplayFailures()));
        final SessionContext session = restarted.createSession();
        run(restarted, session, "USE SCHEMA d.PUBLIC");
        requireUntouched(restarted, session);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aLoadInARefusedCommitIsLoadedAgain(final boolean parallel) throws IOException {
        prepare(parallel, false);
        final Path file = dir.resolve("rows.csv");
        Files.write(file, "7\n8\n".getBytes(StandardCharsets.UTF_8));
        run(a, "CREATE STAGE st", "PUT 'file://" + file + "' @st AUTO_COMPRESS = FALSE");
        run(a, "COPY INTO z9 FROM @st");
        run(a, "BEGIN", "TRUNCATE TABLE z9", "COPY INTO a0 FROM @st", "INSERT INTO h VALUES (1, 1)");
        run(b, "INSERT INTO h VALUES (1, 2)");
        assertEquals(REFUSED, refused(a, "COMMIT").getMessage());
        assertEquals("0", run(a, "SELECT COUNT(*) FROM a0"));
        assertEquals("2", run(a, "SELECT COUNT(*) FROM z9"));
        assertEquals("1", run(a, "SELECT COUNT(*) FROM INFORMATION_SCHEMA.LOAD_HISTORY"));
        // The TRUNCATE did not happen, so z9's file stays loaded; a0's load did not, so its file is loaded now.
        assertEquals(NONE_LOADED, run(b, "COPY INTO z9 FROM @st"));
        run(b, "COPY INTO a0 FROM @st");
        assertEquals("7 | 8", run(a, "SELECT x FROM a0 ORDER BY x"));
        assertEquals(NONE_LOADED, run(a, "COPY INTO a0 FROM @st"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamReadByARefusedCommitIsNotConsumed(final boolean parallel) {
        prepare(parallel, false);
        run(b, "INSERT INTO t VALUES (5)");
        run(a, "BEGIN", "INSERT INTO a0 SELECT x FROM s", "INSERT INTO h VALUES (1, 1)");
        run(b, "INSERT INTO h VALUES (1, 2)");
        assertEquals(REFUSED, refused(a, "COMMIT").getMessage());
        assertEquals("5", run(b, "SELECT x FROM s"));
        run(b, "INSERT INTO a0 SELECT x FROM s");
        assertEquals("5", run(a, "SELECT x FROM a0"));
        assertEquals("0", run(a, "SELECT COUNT(*) FROM s"));
    }

    /** Leaves work for the end of session a's transaction which looks at the tables and then fails, or does not. */
    private void leaveForTheEnd(final boolean fails, final List<String> seen) {
        final TransactionManager transactions = engine.getEngine().getTransactionManager();
        Transaction open = null;
        for (final Transaction each : transactions.getActiveTransactions()) {
            assertNull(open, "one transaction is open");
            open = each;
        }
        final TableStorage table = engine.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
        open.onOutcome(new TransactionOutcome() {
            @Override
            public void committed() {
                seen.add("committed, part-way " + table.isApplying() + ", rows " + table.rowCountNow());
                if (fails) {
                    throw new IllegalStateException("the end failed");
                }
            }

            @Override
            public void rolledBack() {
                seen.add("rolled back, part-way " + table.isApplying() + ", rows " + table.rowCountNow());
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCommitThatFailsOnceItsRowsAreWrittenTakesThemBack(final boolean parallel) {
        prepare(parallel, false);
        run(a, "INSERT INTO t VALUES (3), (4), (5)", "INSERT INTO a0 SELECT x FROM s", "INSERT INTO t VALUES (6)");
        final TableStorage table = engine.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T");
        final List<Long> ids = table.getRowIds();
        final List<Row> rows = table.scan();
        final int snapshots = table.getSnapshots().size();
        run(a, "BEGIN", "DELETE FROM t WHERE x IN (1, 3, 6)", "UPDATE t SET x = x + 100 WHERE x IN (2, 5)",
            "INSERT INTO t VALUES (7), (8)", "INSERT INTO z9 VALUES (1)");
        final List<String> seen = new ArrayList<String>();
        leaveForTheEnd(true, seen);

        final RuntimeException failure = refused(a, "COMMIT");

        assertEquals(REFUSED, failure.getMessage());
        assertEquals("the end failed", failure.getCause().getMessage());
        assertEquals("[committed, part-way true, rows 5, rolled back, part-way true, rows 6]", seen.toString());
        assertFalse(table.isApplying(), "the tables may be read again");
        assertEquals(ids, table.getRowIds(), "each row stands where it stood, under its identity");
        assertEquals(rows, table.scan());
        for (int i = snapshots; i < table.getSnapshots().size(); i++) {
            assertEquals(rows, table.getSnapshots().get(i).rows, "no point in time holds the rows taken back");
        }
        assertEquals("0", run(b, "SELECT COUNT(*) FROM z9"));
        assertEquals("6", run(b, "SELECT x FROM s"), "the stream lists what was committed before");
        // The tables and the stream work on.
        run(b, "DELETE FROM t WHERE x = 1", "INSERT INTO t VALUES (9)");
        assertEquals("2,3,4,5,6,9", run(a, T_ROWS));
        assertEquals("1 | 6 | 9", run(a, "SELECT x FROM s ORDER BY x"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theTablesArePartWayUntilTheCommitIsComplete(final boolean parallel) {
        prepare(parallel, false);
        run(a, "BEGIN", "INSERT INTO t VALUES (3)");
        final List<String> seen = new ArrayList<String>();
        leaveForTheEnd(false, seen);
        run(a, "COMMIT");
        assertEquals("[committed, part-way true, rows 3]", seen.toString());
        assertFalse(engine.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T").isApplying());
        assertEquals("1,2,3", run(b, T_ROWS));
        assertEquals("3", run(b, "SELECT x FROM s"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(120)
    public void aQueryBesideACommitThatIsTakenBackAnswersTheRowsBefore(final boolean parallel) throws Exception {
        prepare(parallel, false);
        run(a, "BEGIN", "UPDATE t SET x = x + 100", "INSERT INTO t VALUES (3)");
        final String[] answered = new String[1];
        final Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                answered[0] = FailedCommitAppliesNothingTest.this.run(b, T_ROWS);
            }
        });
        Transaction open = null;
        for (final Transaction each : engine.getEngine().getTransactionManager().getActiveTransactions()) {
            open = each;
        }
        // Work that holds the rows of the tables alone, so the query may compute meanwhile.
        open.onOutcome(new RowsHeldOutcome() {
            @Override
            public void committed() {
                reader.start();
                // Until the query is over or waits for the COMMIT to end.
                while (reader.getState() == Thread.State.NEW || reader.getState() == Thread.State.RUNNABLE) {
                    Thread.onSpinWait();
                }
                throw new IllegalStateException("the end failed");
            }

            @Override
            public void rolledBack() {
                // Nothing was kept.
            }
        });
        assertEquals(REFUSED, refused(a, "COMMIT").getMessage());
        reader.join();
        assertEquals("1,2", answered[0]);
        assertEquals("1,2", run(b, T_ROWS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(300)
    public void sessionsRacingForKeysCommitWholeOrNotAtAll(final boolean parallel) throws Exception {
        prepare(parallel, false);
        final int writers = 4;
        final int rounds = 25;
        final AtomicInteger committed = new AtomicInteger();
        final AtomicInteger writing = new AtomicInteger(writers);
        final Queue<String> wrong = new ConcurrentLinkedQueue<String>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int w = 0; w < writers; w++) {
            final int seed = w;
            threads.add(new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final SessionContext own = engine.createSession();
                        FailedCommitAppliesNothingTest.this.run(own, "USE SCHEMA d.PUBLIC");
                        for (int i = 0; i < rounds; i++) {
                            // Each key is wanted by every session about as often as it is taken first by one.
                            final String key = String.valueOf(i / 2);
                            if (commitsWhole(own, key, seed)) {
                                committed.incrementAndGet();
                            }
                        }
                    } catch (final RuntimeException e) {
                        wrong.add("writer: " + e.getMessage() + " " + e.getCause());
                    } finally {
                        writing.decrementAndGet();
                    }
                }
            }));
        }
        threads.add(new Thread(new Runnable() {
            @Override
            public void run() {
                while (writing.get() > 0) {
                    final String seen = FailedCommitAppliesNothingTest.this.run(b, """
                        SELECT (SELECT COUNT(*) FROM a0) || ' ' || (SELECT COUNT(*) FROM h) || ' '
                          || (SELECT COUNT(*) FROM z9)""");
                    final String[] counts = seen.split(" ");
                    if (!counts[0].equals(counts[1]) || !counts[0].equals(counts[2])) {
                        wrong.add("a reader saw " + seen);
                    }
                }
            }
        }));
        for (final Thread thread : threads) {
            thread.start();
        }
        for (final Thread thread : threads) {
            thread.join();
        }
        assertEquals("[]", wrong.toString());
        final String expected = String.valueOf(committed.get());
        assertEquals(expected, run(a, "SELECT COUNT(*) FROM a0"));
        assertEquals(expected, run(a, "SELECT COUNT(*) FROM z9"));
        assertEquals(expected, run(a, "SELECT COUNT(DISTINCT id) FROM h"));
        assertEquals(expected, run(a, "SELECT COUNT(*) FROM h"));
    }

    /** A transaction over three tables which takes a key; false when another session took it first. */
    private boolean commitsWhole(final SessionContext own, final String key, final int seed) {
        run(own, "BEGIN", "INSERT INTO a0 VALUES (" + key + ")");
        try {
            run(own, "INSERT INTO h VALUES (" + key + ", " + seed + ")");
        } catch (final RuntimeException taken) {
            run(own, "ROLLBACK");
            if (!"Primary key already exists".equals(taken.getMessage())) {
                throw taken;
            }
            return false;
        }
        run(own, "INSERT INTO z9 VALUES (" + key + ")");
        try {
            run(own, "COMMIT");
            return true;
        } catch (final RuntimeException refused) {
            if (!REFUSED.equals(refused.getMessage())) {
                throw refused;
            }
            return false;
        }
    }
}
