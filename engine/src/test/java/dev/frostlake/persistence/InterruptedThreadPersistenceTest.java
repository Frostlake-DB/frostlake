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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A thread whose interrupt flag is set writes and reads what the engine keeps on disk beside the write-ahead log as
 * any other thread does: a save of a snapshot-only engine, an engine's copy, a start from a save or a checkpoint, the
 * file a load purged and the forcing of a directory's entries all complete, nothing is left half-written, and the
 * flag is still set for the caller.
 */
public class InterruptedThreadPersistenceTest {

    @TempDir
    Path dir;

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
        }, "interrupted-writer");
        thread.start();
        BoundedWait.join(thread);
        if (failed.get() != null) {
            throw new AssertionError("the interrupted thread's work failed", failed.get());
        }
        return flagKept.get();
    }

    /** A data directory of the test with stages of its own, so that an engine starting on it adopts no other's. */
    private Path dataDir(final String name) throws IOException {
        final Path data = dir.resolve(name);
        Files.createDirectories(data.resolve("stages"));
        return data;
    }

    private static EngineConfig snapshotConfig(final Path data, final boolean parallelWrites) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        if (parallelWrites) {
            cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        }
        return cfg;
    }

    private static EngineConfig walConfig(final Path data) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        return cfg;
    }

    /** A query's first column, one value per row. */
    private static List<String> column(final DatabaseEngine engine, final String sql) {
        final List<String> values = new ArrayList<String>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            values.add(String.valueOf(row.getValues().get(0)));
        }
        return values;
    }

    /** The names of a directory's entries, sorted. */
    private static List<String> entries(final Path directory) throws IOException {
        final List<String> names = new ArrayList<String>();
        try (DirectoryStream<Path> listed = Files.newDirectoryStream(directory)) {
            for (final Path entry : listed) {
                names.add(entry.getFileName().toString());
            }
        }
        Collections.sort(names);
        return names;
    }

    @Test
    public void aDirectoryAndAFileAreForcedByAnInterruptedThread() throws Exception {
        final Path file = dir.resolve("forced.dat");
        Files.write(file, new byte[] {1, 2, 3});
        assumeTrue(DurableFiles.syncDirectory(dir), "the platform forces a directory's entries");
        final AtomicBoolean forced = new AtomicBoolean();
        final boolean flagKept = onInterruptedThread(new Callable<Object>() {
            @Override
            public Object call() throws IOException {
                forced.set(DurableFiles.syncDirectory(dir));
                DurableFiles.syncFile(file);
                return null;
            }
        });
        assertTrue(forced.get(), "the directory's entries are forced");
        assertTrue(flagKept, "the interrupt flag is still set for the caller");
    }

    private void aSaveOfAnInterruptedThreadIsWhole(final boolean parallelWrites) throws Exception {
        final Path data = dataDir("saved");
        final EngineConfig cfg = snapshotConfig(data, parallelWrites);
        final DatabaseEngine first = new DatabaseEngine(cfg);
        first.execute("CREATE DATABASE d");
        first.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        first.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
        // The first save of the directory, made by the engine's shutdown.
        assertTrue(onInterruptedThread(new Callable<Object>() {
            @Override
            public Object call() {
                first.shutdown();
                return null;
            }
        }), "the interrupt flag is still set for the caller");
        assertEquals(Arrays.asList("CURRENT", "gen-000001", "stages"), entries(data));
        // An engine started by an interrupted thread reads the save, and its own save replaces it.
        final AtomicReference<List<String>> read = new AtomicReference<List<String>>();
        assertTrue(onInterruptedThread(new Callable<Object>() {
            @Override
            public Object call() {
                final DatabaseEngine second = new DatabaseEngine(cfg);
                try {
                    read.set(column(second, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
                    second.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
                } finally {
                    second.shutdown();
                }
                return null;
            }
        }), "the interrupt flag is still set for the caller");
        assertEquals(Arrays.asList("1"), read.get());
        assertEquals(Arrays.asList("CURRENT", "gen-000002", "stages"), entries(data));
        final DatabaseEngine third = new DatabaseEngine(cfg);
        try {
            assertEquals(Arrays.asList("1", "2"), column(third, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        } finally {
            third.shutdown();
        }
    }

    @Test
    public void aSaveOfAnInterruptedThreadIsWhole() throws Exception {
        aSaveOfAnInterruptedThreadIsWhole(false);
    }

    @Test
    public void aSaveOfAnInterruptedThreadIsWholeWhenWritesRunBeside() throws Exception {
        aSaveOfAnInterruptedThreadIsWhole(true);
    }

    private static List<String> query(final Connection connection, final String sql) throws Exception {
        final List<String> values = new ArrayList<String>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    /** A data directory opened, written and closed through the driver by interrupted threads, then read again. */
    private void aFileEngineOpensAndClosesOnAnInterruptedThread(final String name, final String options)
            throws Exception {
        final Path data = dataDir(name);
        final String url = "jdbc:frostlake:file:" + data + options;
        for (int round = 1; round <= 2; round++) {
            final int value = round;
            assertTrue(onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() throws Exception {
                    try (Connection connection = DriverManager.getConnection(url);
                         Statement statement = connection.createStatement()) {
                        statement.execute("CREATE DATABASE IF NOT EXISTS d");
                        statement.execute("CREATE TABLE IF NOT EXISTS d.PUBLIC.t (i INT)");
                        statement.execute("INSERT INTO d.PUBLIC.t VALUES (" + value + ")");
                    } finally {
                        DatabaseDriver.closeFileEngine(data.toString());
                    }
                    return null;
                }
            }), "the interrupt flag is still set for the caller");
        }
        try (Connection connection = DriverManager.getConnection(url)) {
            assertEquals(Arrays.asList("1", "2"), query(connection, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        } finally {
            DatabaseDriver.closeFileEngine(data.toString());
        }
    }

    @Test
    public void aSnapshotOnlyFileEngineOpensAndClosesOnAnInterruptedThread() throws Exception {
        aFileEngineOpensAndClosesOnAnInterruptedThread("snapshots", "?wal=false");
    }

    @Test
    public void aLoggedFileEngineOpensAndClosesOnAnInterruptedThread() throws Exception {
        aFileEngineOpensAndClosesOnAnInterruptedThread("logged", "");
    }

    @Test
    public void anEngineStartsFromACheckpointOnAnInterruptedThread() throws Exception {
        final Path data = dataDir("checkpointed");
        final DatabaseEngine first = new DatabaseEngine(walConfig(data));
        try {
            first.execute("CREATE DATABASE d");
            first.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            first.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
            first.checkpoint();
            first.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
        } finally {
            first.shutdown();
        }
        final AtomicReference<List<String>> read = new AtomicReference<List<String>>();
        final AtomicReference<String> failures = new AtomicReference<String>();
        final AtomicReference<String> counted = new AtomicReference<String>();
        assertTrue(onInterruptedThread(new Callable<Object>() {
            @Override
            public Object call() {
                final DatabaseEngine second = new DatabaseEngine(walConfig(data));
                try {
                    failures.set(String.valueOf(second.getWalReplayFailures()));
                    read.set(column(second, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
                    // A statement the log holds no record of: its time-travel point is kept beside the log.
                    counted.set(column(second, "SELECT LAST_QUERY_ID()").get(0));
                    second.execute("INSERT INTO d.PUBLIC.t VALUES (3)");
                } finally {
                    second.shutdown();
                }
                return null;
            }
        }), "the interrupt flag is still set for the caller");
        assertEquals("[]", failures.get());
        assertEquals(Arrays.asList("1", "2"), read.get());
        final DatabaseEngine third = new DatabaseEngine(walConfig(data));
        try {
            assertEquals(Arrays.asList("2"), column(third,
                "SELECT COUNT(*) FROM d.PUBLIC.t AT(STATEMENT => '" + counted.get() + "')"),
                "the points beside the log were open for the engine an interrupted thread started");
        } finally {
            third.shutdown();
        }
    }

    @Test
    public void anEngineIsCopiedByAnInterruptedThread() throws Exception {
        final Path copy = dir.resolve("copy");
        final DatabaseEngine source = new DatabaseEngine();
        final DatabaseEngine target = new DatabaseEngine();
        try {
            source.execute("CREATE DATABASE d");
            source.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            source.execute("INSERT INTO d.PUBLIC.t VALUES (1), (2)");
            source.execute("CREATE STAGE d.PUBLIC.st");
            final Path rows = dir.resolve("rows.csv");
            Files.write(rows, "7\n".getBytes(StandardCharsets.UTF_8));
            source.execute("PUT 'file://" + rows + "' @d.PUBLIC.st AUTO_COMPRESS = FALSE");
            assertTrue(onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() throws Exception {
                    source.checkpointStateTo(copy);
                    target.restoreStateFrom(copy);
                    return null;
                }
            }), "the interrupt flag is still set for the caller");
            assertEquals(Arrays.asList("1", "2"), column(target, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
            assertEquals(Arrays.asList("7"), column(target, "SELECT $1 FROM @d.PUBLIC.st"));
        } finally {
            source.shutdown();
            target.shutdown();
        }
    }

    @Test
    public void aFilePurgedByAnInterruptedThreadIsHeldForTheReplay() throws Exception {
        final Path data = dataDir("purged");
        // Left running when the next one starts on its log, as a process that ended would leave it.
        final ConcurrentDatabaseEngine first = new ConcurrentDatabaseEngine(walConfig(data));
        final ConcurrentDatabaseEngine recovered;
        try {
            final SessionContext loader = first.createSession();
            final SessionContext other = first.createSession();
            first.execute("CREATE DATABASE d", loader);
            first.execute("CREATE TABLE d.PUBLIC.t (i INT)", loader);
            first.execute("CREATE TABLE d.PUBLIC.o (i INT)", loader);
            first.execute("CREATE STAGE d.PUBLIC.st", loader);
            final Path rows = Files.createDirectories(dir.resolve("input")).resolve("rows.csv");
            // Too long for a record, and the directory that would hold the rows beside the log cannot be made: the
            // log takes the load without them, and its replay reads the purged file.
            final String text = "1\n2\n3\n" + "0\n".repeat(20000);
            Files.write(rows, text.getBytes(StandardCharsets.UTF_8));
            Files.write(data.resolve("wal-refreshes"), new byte[0]);
            first.execute("PUT 'file://" + rows + "' @d.PUBLIC.st AUTO_COMPRESS = FALSE", loader);
            // Another session's open transaction holds the checkpoint off that would let go of the purged file.
            first.execute("BEGIN", other);
            first.execute("INSERT INTO d.PUBLIC.o VALUES (99)", other);
            assertTrue(onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() {
                    first.execute("COPY INTO d.PUBLIC.t FROM @d.PUBLIC.st PURGE = TRUE", loader);
                    return null;
                }
            }), "the interrupt flag is still set for the caller");
            assertEquals(0, first.executeQuery("LIST @d.PUBLIC.st", loader).getRows().size(),
                "the load purged the stage");
            final Path generation = data.resolve("wal-purged").resolve("0");
            final List<String> held = entries(generation);
            assertEquals(2, held.size(), "the purged file and the place it came from: " + held);
            assertTrue(held.get(0).endsWith(".data") && held.get(1).endsWith(".origin"), String.valueOf(held));
            assertEquals(text,
                new String(Files.readAllBytes(generation.resolve(held.get(0))), StandardCharsets.UTF_8));
            assertTrue(Files.size(generation.resolve(held.get(1))) > 0L, "the place is written whole");
            // An interrupted thread's recovery puts the file back for the replayed load, which purges it again.
            final AtomicReference<ConcurrentDatabaseEngine> started = new AtomicReference<ConcurrentDatabaseEngine>();
            assertTrue(onInterruptedThread(new Callable<Object>() {
                @Override
                public Object call() {
                    started.set(new ConcurrentDatabaseEngine(walConfig(data)));
                    return null;
                }
            }), "the interrupt flag is still set for the caller");
            recovered = started.get();
        } finally {
            first.shutdown();
        }
        try {
            assertEquals("[]", String.valueOf(recovered.getEngine().getWalReplayFailures()));
            final SessionContext session = recovered.createSession();
            assertEquals("6", String.valueOf(recovered.executeQuery("SELECT SUM(i) FROM d.PUBLIC.t", session)
                .getRows().get(0).getValue(0)));
            assertEquals(0, recovered.executeQuery("LIST @d.PUBLIC.st", session).getRows().size(),
                "the purged file stays purged");
        } finally {
            recovered.shutdown();
        }
    }

    @Test
    public void aHoldTakesAndGivesBackAFileOnAnInterruptedThread() throws Exception {
        final Path root = dir.resolve("hold");
        final PurgedFileHold hold = new PurgedFileHold(root);
        final Path staged = dir.resolve("staged.csv");
        Files.write(staged, "1\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(onInterruptedThread(new Callable<Object>() {
            @Override
            public Object call() throws IOException {
                hold.hold(staged);
                return null;
            }
        }), "the interrupt flag is still set for the caller");
        assertFalse(Files.exists(staged), "the file is off its stage");
        assertEquals(2, entries(root.resolve("0")).size());
        assertTrue(onInterruptedThread(new Callable<Object>() {
            @Override
            public Object call() {
                assertEquals(1, hold.restore(0));
                return null;
            }
        }), "the interrupt flag is still set for the caller");
        assertEquals("1\n", new String(Files.readAllBytes(staged), StandardCharsets.UTF_8));
    }
}
