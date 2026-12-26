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

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An engine shuts down once. A second call - a connection's close after a shutdown hook's, a wrapper's after its
 * owner's - writes no second save and no checkpoint against the log the first one closed, and one made while another
 * thread shuts the engine down returns once that has, having done none of the work itself. With snapshots alone and
 * with the write-ahead log, in both lock modes, on an engine used alone and behind sessions.
 *
 * <p>The directories the engine writes are read, so the class is embedded-only.
 */
public class ShutdownOnceTest {

    private static final String FAILED = "Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 41 : "
        + "Division by zero";

    @TempDir
    Path dir;

    private EngineConfig snapshotConfig(final boolean parallelWrites) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dir.toString());
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return cfg;
    }

    private EngineConfig walConfig(final boolean parallelWrites) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return cfg;
    }

    /** The names of a directory's entries, sorted; none for a directory that is not there. */
    private static List<String> entries(final Path directory) throws IOException {
        final List<String> names = new ArrayList<String>();
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> listed = Files.newDirectoryStream(directory)) {
                for (final Path entry : listed) {
                    final String name = entry.getFileName().toString();
                    // The directory the checkpoints share for their rows is no checkpoint.
                    if (!name.equals("rows")) {
                        names.add(name);
                    }
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    private static List<String> values(final DatabaseEngine engine, final String sql) {
        final List<String> values = new ArrayList<String>();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            values.add(String.valueOf(row.getValue(0)));
        }
        return values;
    }

    /** The log an engine closes as it shuts down. */
    private static Object logOf(final DatabaseEngine engine) throws Exception {
        final Field walField = DatabaseEngine.class.getDeclaredField("wal");
        walField.setAccessible(true);
        return walField.get(engine);
    }

    private static Thread shutDownOn(final String name, final DatabaseEngine engine,
                                     final AtomicReference<Throwable> met) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.shutdown();
                } catch (final Throwable raised) {
                    met.set(raised);
                }
            }
        }, name);
        thread.start();
        return thread;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSecondShutdownWritesNoSecondSave(final boolean parallelWrites) throws IOException {
        Files.createDirectories(dir.resolve("stages"));
        final DatabaseEngine engine = new DatabaseEngine(snapshotConfig(parallelWrites));
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1), (2)");
        engine.shutdown();
        assertEquals(Arrays.asList("CURRENT", "gen-000001", "stages"), entries(dir));
        engine.shutdown();
        engine.shutdown();
        assertEquals(Arrays.asList("CURRENT", "gen-000001", "stages"), entries(dir), "one save for the one shutdown");
        assertEquals("gen-000001", new String(Files.readAllBytes(dir.resolve("CURRENT")), StandardCharsets.UTF_8));
        final DatabaseEngine restarted = new DatabaseEngine(snapshotConfig(parallelWrites));
        try {
            assertEquals(Arrays.asList("1", "2"), values(restarted, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        } finally {
            restarted.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSecondShutdownOfAnEngineBehindSessionsWritesNoSecondSave(final boolean parallelWrites)
            throws IOException {
        Files.createDirectories(dir.resolve("stages"));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(snapshotConfig(parallelWrites));
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", session);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)", session);
        engine.shutdown();
        assertEquals(Arrays.asList("CURRENT", "gen-000001", "stages"), entries(dir));
        // The wrapper's again, and the engine's own, as its owner may call it afterwards.
        engine.shutdown();
        engine.getEngine().shutdown();
        assertEquals(Arrays.asList("CURRENT", "gen-000001", "stages"), entries(dir), "one save for the one shutdown");
    }

    /**
     * An engine with the log that owes a checkpoint it cannot write: a procedure wrote a row and failed, which no log
     * record carries, and a file stands where each of the next two checkpoints goes - the one the failed CALL owes,
     * and the one the shutdown tries in its place.
     */
    private DatabaseEngine owingEngine(final boolean parallelWrites) throws IOException {
        Files.createDirectories(dir.resolve("stages"));
        final DatabaseEngine engine = new DatabaseEngine(walConfig(parallelWrites));
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE TABLE runs (n VARCHAR)");
        engine.execute("CREATE PROCEDURE writes_and_fails() RETURNS INT LANGUAGE SQL AS $$ BEGIN "
            + "INSERT INTO runs VALUES ('proc'); SELECT 1/0; RETURN 1; END $$");
        final Path checkpoints = Files.createDirectories(dir.resolve("wal-checkpoints"));
        Files.write(checkpoints.resolve("cp-1"), new byte[] {1});
        Files.write(checkpoints.resolve("cp-2"), new byte[] {1});
        String refusal = null;
        try {
            engine.execute("CALL writes_and_fails()");
        } catch (final RuntimeException refused) {
            refusal = refused.getMessage();
        }
        assertEquals(FAILED, refusal);
        return engine;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSecondShutdownWritesNoCheckpointAgainstTheClosedLog(final boolean parallelWrites)
            throws IOException {
        final DatabaseEngine engine = owingEngine(parallelWrites);
        final Path checkpoints = dir.resolve("wal-checkpoints");
        engine.shutdown();
        // Neither checkpoint could be written, so one is still owed; the log is closed.
        assertEquals(Arrays.asList("cp-1", "cp-2"), entries(checkpoints));
        assertEquals(1L, Files.size(checkpoints.resolve("cp-1")));
        assertEquals(1L, Files.size(checkpoints.resolve("cp-2")));
        Files.delete(checkpoints.resolve("cp-1"));
        Files.delete(checkpoints.resolve("cp-2"));
        final byte[] log = Files.readAllBytes(WriteAheadLog.fileOf(dir.resolve("wal.log")));
        // Nothing stands in a checkpoint's way now: a shutdown that ran again would write its snapshot, and could
        // not note it in the log.
        engine.shutdown();
        assertEquals(Collections.<String>emptyList(), entries(checkpoints), "no snapshot the log does not name");
        assertArrayEquals(log, Files.readAllBytes(WriteAheadLog.fileOf(dir.resolve("wal.log"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aShutdownBesideAnotherDoesNoneOfTheWorkItself(final boolean parallelWrites) throws Exception {
        final DatabaseEngine engine = owingEngine(parallelWrites);
        final Path checkpoints = dir.resolve("wal-checkpoints");
        final AtomicReference<Throwable> firstMet = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> secondMet = new AtomicReference<Throwable>();
        final Thread first;
        final Thread second;
        // The first shutdown is held where it closes the log, holding the engine; the second waits for the engine.
        synchronized (logOf(engine)) {
            first = shutDownOn("first", engine, firstMet);
            BlockedThread.await(first, DatabaseEngine.class, "closeLogs", null);
            second = shutDownOn("second", engine, secondMet);
            BlockedThread.await(second, DatabaseEngine.class, "enterExclusive", "shutDownAlone");
        }
        BoundedWait.join(first);
        BoundedWait.join(second);
        assertNull(firstMet.get(), String.valueOf(firstMet.get()));
        assertNull(secondMet.get(), String.valueOf(secondMet.get()));
        // The first tried the checkpoint a file stands in the way of. Nothing stands in the way of the next one,
        // which a second run of the work would have written.
        assertEquals(Arrays.asList("cp-1", "cp-2"), entries(checkpoints));
        assertTrue(Files.isRegularFile(checkpoints.resolve("cp-2")));
    }
}
