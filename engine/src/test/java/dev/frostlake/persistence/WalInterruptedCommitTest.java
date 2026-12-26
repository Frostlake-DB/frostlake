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

package dev.frostlake.persistence;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DatabaseDriver;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread whose interrupt flag is set writes the write-ahead log as any other does: its commit is durable, the flag
 * is still set when the statement returns, and the log stays open for the commits of every session after it.
 */
public class WalInterruptedCommitTest {

    @TempDir
    Path dir;

    private EngineConfig walConfig(final boolean parallelWrites) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        if (parallelWrites) {
            cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        }
        return cfg;
    }

    /**
     * Runs the work on a thread of its own whose interrupt flag is set before the work begins.
     *
     * @param work what the interrupted thread does
     * @return whether the flag was still set once the work had ended
     */
    private static boolean onInterruptedThread(final Callable<Object> work) throws Exception {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicBoolean flagKept = new AtomicBoolean();
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Thread.currentThread().interrupt();
                try {
                    work.call();
                } catch (final Throwable e) {
                    failed.set(e);
                }
                flagKept.set(Thread.currentThread().isInterrupted());
            }
        }, "interrupted-committer");
        thread.start();
        BoundedWait.join(thread);
        if (failed.get() != null) {
            throw new AssertionError("the interrupted thread's work failed", failed.get());
        }
        return flagKept.get();
    }

    /** A query's first column, one value per row. */
    private static List<String> column(final DatabaseEngine engine, final String sql) {
        final List<String> values = new ArrayList<String>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            values.add(String.valueOf(row.getValues().get(0)));
        }
        return values;
    }

    /** What an engine recovering from the log answers, with no replay failing. */
    private List<String> recovered(final boolean parallelWrites, final String check) {
        final DatabaseEngine recovered = new DatabaseEngine(walConfig(parallelWrites));
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            return column(recovered, check);
        } finally {
            recovered.shutdown();
        }
    }

    private void commitsOfAnInterruptedThreadAreDurable(final boolean parallelWrites) throws Exception {
        final DatabaseEngine engine = new DatabaseEngine(walConfig(parallelWrites));
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE SCHEMA d.PUBLIC");
            engine.execute("CREATE TABLE t (i INT)");
            final boolean flagKept = onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() {
                    // A commit of one statement, a statement logged outside a transaction, and an explicit commit.
                    engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
                    engine.execute("CREATE TABLE d.PUBLIC.made_interrupted (i INT)");
                    engine.execute("BEGIN TRANSACTION");
                    engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
                    engine.execute("COMMIT");
                    return null;
                }
            });
            assertTrue(flagKept, "the interrupt flag is still set for the caller");
            // The log is open for every commit after it.
            engine.execute("INSERT INTO t VALUES (3)");
            engine.execute("CREATE TABLE made_after (i INT)");
            assertEquals(Arrays.asList("1", "2", "3"), column(engine, "SELECT i FROM t ORDER BY i"));
        } finally {
            engine.shutdown();
        }
        assertEquals(Arrays.asList("1", "2", "3"), recovered(parallelWrites, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        assertEquals(Arrays.asList("0", "0"), recovered(parallelWrites, """
            SELECT COUNT(*) FROM d.PUBLIC.made_interrupted
            UNION ALL SELECT COUNT(*) FROM d.PUBLIC.made_after"""));
    }

    @Test
    public void commitsOfAnInterruptedThreadAreDurable() throws Exception {
        commitsOfAnInterruptedThreadAreDurable(false);
    }

    @Test
    public void commitsOfAnInterruptedThreadAreDurableWhenWritesRunBeside() throws Exception {
        commitsOfAnInterruptedThreadAreDurable(true);
    }

    @Test
    public void aCheckpointOfAnInterruptedThreadIsWrittenAndTheLogStaysOpen() throws Exception {
        final DatabaseEngine engine = new DatabaseEngine(walConfig(false));
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE SCHEMA d.PUBLIC");
            engine.execute("CREATE TABLE t (i INT)");
            engine.execute("INSERT INTO t VALUES (1)");
            final boolean flagKept = onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() {
                    engine.checkpoint();
                    return null;
                }
            });
            assertTrue(flagKept, "the interrupt flag is still set for the caller");
            assertTrue(Files.isDirectory(dir.resolve("wal-checkpoints").resolve("cp-1")), "the checkpoint is written");
            final WriteAheadLog log = new WriteAheadLog(dir.resolve("wal.log"));
            try {
                final List<WalRecord> records = log.readAll();
                assertEquals(1, records.size(), "the log is cut back to the checkpoint's marker");
                assertEquals(WalRecordType.CHECKPOINT, records.get(0).getType());
            } finally {
                log.close();
            }
            engine.execute("INSERT INTO t VALUES (2)");
        } finally {
            engine.shutdown();
        }
        assertEquals(Arrays.asList("1", "2"), recovered(false, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
    }

    private void aRequestOfAnInterruptedThreadCommits(final boolean parallelWrites) throws Exception {
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(walConfig(parallelWrites));
        try {
            final SessionContext first = engine.createSession();
            final SessionContext second = engine.createSession();
            engine.execute("CREATE DATABASE d", first);
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", first);
            final boolean flagKept = onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() {
                    engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)", first);
                    engine.execute("CREATE TABLE d.PUBLIC.made_interrupted (i INT)", first);
                    return null;
                }
            });
            assertTrue(flagKept, "the interrupt flag is still set for the caller");
            engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)", second);
            engine.execute("INSERT INTO d.PUBLIC.t VALUES (3)", first);
        } finally {
            engine.shutdown();
        }
        assertEquals(Arrays.asList("1", "2", "3"), recovered(parallelWrites, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        assertEquals(Arrays.asList("0"), recovered(parallelWrites, "SELECT COUNT(*) FROM d.PUBLIC.made_interrupted"));
    }

    @Test
    public void aRequestOfAnInterruptedThreadCommits() throws Exception {
        aRequestOfAnInterruptedThreadCommits(false);
    }

    @Test
    public void aRequestOfAnInterruptedThreadCommitsWhenWritesRunBeside() throws Exception {
        aRequestOfAnInterruptedThreadCommits(true);
    }

    @Test
    public void aFileConnectionOfAnInterruptedThreadCommitsAndAnotherConnectionCommitsAfterIt() throws Exception {
        Class.forName("dev.frostlake.jdbc.DatabaseDriver");
        final Path data = dir.resolve("data");
        final String url = "jdbc:frostlake:file:" + data;
        try {
            try (Connection setUp = DriverManager.getConnection(url);
                 Statement statement = setUp.createStatement()) {
                statement.execute("CREATE DATABASE d");
                statement.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            }
            final boolean flagKept = onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() throws Exception {
                    try (Connection interrupted = DriverManager.getConnection(url);
                         Statement statement = interrupted.createStatement()) {
                        statement.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
                        interrupted.setAutoCommit(false);
                        statement.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
                        interrupted.commit();
                    }
                    return null;
                }
            });
            assertTrue(flagKept, "the interrupt flag is still set for the caller");
            try (Connection second = DriverManager.getConnection(url);
                 Statement statement = second.createStatement()) {
                statement.execute("INSERT INTO d.PUBLIC.t VALUES (3)");
            }
            DatabaseDriver.closeFileEngine(data.toString());
            try (Connection reopened = DriverManager.getConnection(url);
                 Statement statement = reopened.createStatement();
                 ResultSet rows = statement.executeQuery(
                     "SELECT LISTAGG(i, ',') WITHIN GROUP (ORDER BY i) FROM d.PUBLIC.t")) {
                assertTrue(rows.next());
                assertEquals("1,2,3", rows.getString(1));
            }
        } finally {
            DatabaseDriver.closeFileEngine(data.toString());
        }
    }

    @Test
    public void theLogItselfAppendsReadsAndCompactsOnAnInterruptedThread() throws Exception {
        final WriteAheadLog log = new WriteAheadLog(dir.resolve("own.log"));
        try {
            log.appendTransaction(Arrays.asList("before"));
            final boolean flagKept = onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() throws IOException {
                    log.appendTransaction(Arrays.asList("interrupted"));
                    log.appendCounters(Arrays.asList(new CounterMark("SEQUENCE", "D", "S", "Q", 7L)));
                    assertEquals(3, log.readAll().size());
                    log.appendCheckpoint("cp-1");
                    log.truncateToCheckpoint("cp-1");
                    return null;
                }
            });
            assertTrue(flagKept, "the interrupt flag is still set for the caller");
            log.appendTransaction(Arrays.asList("after"));
            final List<WalRecord> records = log.readAll();
            assertEquals(2, records.size());
            assertEquals(WalRecordType.CHECKPOINT, records.get(0).getType());
            assertEquals(Arrays.asList("after"), records.get(1).getStatements());
        } finally {
            log.close();
        }
    }

    @Test
    public void aTornRecordIsCutOffByAnInterruptedThreadsRead() throws Exception {
        final Path path = dir.resolve("torn.log");
        final WriteAheadLog log = new WriteAheadLog(path);
        try {
            log.appendTransaction(Arrays.asList("whole"));
            final Path file = WriteAheadLog.fileOf(path);
            final long whole = Files.size(file);
            // A record a crash tore: that it counts, and the beginning of what follows.
            try (FileOutputStream torn = new FileOutputStream(file.toFile(), true)) {
                torn.write(new byte[] {1, 0, 0});
            }
            final boolean flagKept = onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() throws IOException {
                    assertEquals(1, log.readAll().size());
                    return null;
                }
            });
            assertTrue(flagKept, "the interrupt flag is still set for the caller");
            assertEquals(whole, Files.size(file), "the torn bytes are cut off");
            log.appendTransaction(Arrays.asList("after"));
            assertEquals(2, log.readAll().size());
        } finally {
            log.close();
        }
    }
}
