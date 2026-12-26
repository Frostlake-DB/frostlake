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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The checkpoints an engine on a data directory writes by itself: once the log has grown enough, and as it shuts down;
 * what a checkpoint that was cut short leaves, and what is kept of a log recovery could not re-apply. A crash is a copy
 * of the directory of a running engine.
 */
public class DataDirectoryCheckpointTest {

    private static final int MEGABYTE = 1024 * 1024;

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> running = new ArrayList<ConcurrentDatabaseEngine>();

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine engine : running) {
            engine.shutdown();
        }
    }

    private ConcurrentDatabaseEngine start(final Path data, final boolean parallelWrites) {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DATA_DIRECTORY, data.toString());
        settings.setProperty("concurrency.parallelWrites", String.valueOf(parallelWrites));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(settings));
        running.add(engine);
        return engine;
    }

    private static List<String> checkpoints(final Path data) throws IOException {
        final List<String> names = new ArrayList<String>();
        if (Files.isDirectory(data.resolve("wal-checkpoints"))) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(data.resolve("wal-checkpoints"),
                    "cp-*")) {
                for (final Path entry : entries) {
                    names.add(entry.getFileName().toString());
                }
            }
        }
        names.sort(null);
        return names;
    }

    private static void copy(final Path from, final Path to) throws IOException {
        Files.createDirectories(to);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(from)) {
            for (final Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    copy(entry, to.resolve(entry.getFileName().toString()));
                } else {
                    Files.copy(entry, to.resolve(entry.getFileName().toString()));
                }
            }
        }
    }

    private static String values(final ConcurrentDatabaseEngine engine) {
        final StringBuilder told = new StringBuilder();
        for (final Row row : engine.getEngine()
                .executeQuery("SELECT i FROM d.PUBLIC.t ORDER BY i").getRows()) {
            told.append(told.length() == 0 ? "" : ",").append(row.getValue(0));
        }
        return told.toString();
    }

    private static SessionContext fill(final ConcurrentDatabaseEngine engine) throws Exception {
        final SessionContext session = engine.getOrCreateSession("one");
        engine.execute("CREATE DATABASE d", session);
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT, v VARCHAR)", session);
        return session;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theLogIsCutOnceItHasGrownEnough(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine engine = start(data, parallelWrites);
        final SessionContext session = fill(engine);
        final String megabyte = "x".repeat(MEGABYTE);
        for (int i = 0; i < 63; i++) {
            engine.execute("INSERT INTO d.PUBLIC.t VALUES (" + i + ", '" + megabyte + "')", session);
        }
        assertEquals(Collections.<String>emptyList(), checkpoints(data), "63 megabytes are too few");
        assertTrue(Files.size(WriteAheadLog.fileOf(data.resolve("wal.log"))) > 63L * MEGABYTE);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (63, '" + megabyte + "')", session);
        assertEquals(Collections.singletonList("cp-1"), checkpoints(data));
        assertTrue(Files.size(WriteAheadLog.fileOf(data.resolve("wal.log"))) < 100,
            "the log begins again at the checkpoint");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (64, 'y')", session);
        assertEquals(Collections.singletonList("cp-1"), checkpoints(data), "and grows from there");
        final Path crashed = dir.resolve("crashed");
        copy(data, crashed);
        final ConcurrentDatabaseEngine again = start(crashed, parallelWrites);
        assertEquals("65", String.valueOf(again.getEngine().executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t").getRows()
            .get(0).getValue(0)));
        assertTrue(again.getEngine().getRestoredData().summary().contains("restored 1 table with 65 rows in "));
        assertTrue(again.getEngine().getRestoredData().summary().endsWith(", from checkpoint cp-1 and 1 log record"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStopWritesACheckpointWhateverASessionLeftOpen(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine engine = start(data, parallelWrites);
        final SessionContext session = fill(engine);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1, 'kept')", session);
        final SessionContext open = engine.getOrCreateSession("two");
        engine.execute("BEGIN", open);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (2, 'open')", open);
        engine.shutdown();
        assertEquals(Collections.singletonList("cp-1"), checkpoints(data));
        final ConcurrentDatabaseEngine again = start(data, parallelWrites);
        assertEquals("1", values(again), "what no COMMIT ended is not kept");
        assertTrue(again.getEngine().getRestoredData().summary()
            .endsWith(", from checkpoint cp-1 and 0 log records"));
        again.shutdown();
        assertEquals(Collections.singletonList("cp-1"), checkpoints(data), "nothing was logged, nothing is written");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCheckpointCutShortLosesNothingAndIsCleared(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine engine = start(data, parallelWrites);
        final SessionContext session = fill(engine);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1, 'a')", session);
        engine.getEngine().checkpoint();
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (2, 'b')", session);
        final Path crashed = dir.resolve("crashed");
        copy(data, crashed);
        // Killed while it wrote the next one: its rows are there, and its state, written last, is there in part.
        final Path half = Files.createDirectories(crashed.resolve("wal-checkpoints").resolve("cp-2"));
        Files.write(half.resolve("state.tmp"), new byte[1000]);
        final Path rows = crashed.resolve("wal-checkpoints").resolve("rows");
        Files.write(rows.resolve("r-2.dat"), new byte[1000]);
        final ConcurrentDatabaseEngine again = start(crashed, parallelWrites);
        assertEquals("1,2", values(again));
        assertEquals(Collections.singletonList("cp-1"), checkpoints(crashed));
        assertTrue(Files.exists(rows.resolve("r-1.dat")));
        assertFalse(Files.exists(rows.resolve("r-2.dat")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aLogRecoveryCouldNotReapplyIsKeptAside(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine first = start(data, parallelWrites);
        final SessionContext session = fill(first);
        first.execute("INSERT INTO d.PUBLIC.t VALUES (1, 'a')", session);
        first.shutdown();
        final WriteAheadLog log = new WriteAheadLog(data.resolve("wal.log"));
        try {
            log.appendTransaction(Collections.singletonList("INSERT INTO d.PUBLIC.gone VALUES (2)"));
            log.appendTransaction(Collections.singletonList("INSERT INTO d.PUBLIC.t VALUES (3, 'c')"));
        } finally {
            log.close();
        }
        final byte[] failing = Files.readAllBytes(WriteAheadLog.fileOf(data.resolve("wal.log")));
        final ConcurrentDatabaseEngine second = start(data, parallelWrites);
        assertEquals("1,3", values(second));
        final String warned = second.getEngine().getRestoredData().warning();
        assertTrue(warned.startsWith("Data directory " + data + ": 1 failure while restoring, and what failed is not part"
            + " of the data served; the first: record 1 (INSERT INTO d.PUBLIC.gone VALUES (2)): "), warned);
        assertTrue(warned.endsWith(". The log still holds it: a later start tries again, and the log is copied to a"
            + " wal.log.damaged file in the directory before a checkpoint cuts it"), warned);
        second.shutdown();
        assertTrue(Arrays.equals(failing, Files.readAllBytes(WriteAheadLog.fileOf(data.resolve("wal.log")))),
            "a stop leaves the log to it");
        assertFalse(Files.exists(data.resolve("wal.log.damaged")));
        final DatabaseEngine third = start(data, parallelWrites).getEngine();
        third.checkpoint();
        assertTrue(Arrays.equals(failing, Files.readAllBytes(data.resolve("wal.log.damaged"))));
        third.checkpoint();
        assertFalse(Files.exists(data.resolve("wal.log.damaged.1")), "it is kept once");
        third.shutdown();
        final ConcurrentDatabaseEngine fourth = start(data, parallelWrites);
        assertEquals("1,3", values(fourth));
        assertEquals(null, fourth.getEngine().getRestoredData().warning());
    }

    /** The answer of a statement on one line, a cell after the other. */
    private static String answer(final ConcurrentDatabaseEngine engine, final String sql) {
        final StringBuilder told = new StringBuilder();
        for (final Row row : engine.getEngine().executeQuery(sql).getRows()) {
            told.append(told.length() == 0 ? "" : " | ").append(row.getValues());
        }
        return told.toString();
    }

    /** What stands beside the tables' rows is there after a stop, which wrote a checkpoint, and after a crash. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void streamsTasksDynamicTablesAndSequencesComeBack(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine engine = start(data, parallelWrites);
        final SessionContext session = fill(engine);
        for (final String sql : Arrays.asList("CREATE STREAM d.PUBLIC.s ON TABLE d.PUBLIC.t",
                "CREATE SEQUENCE d.PUBLIC.q", "CREATE WAREHOUSE w",
                "CREATE DYNAMIC TABLE d.PUBLIC.dt TARGET_LAG = '1 day' WAREHOUSE = w AS SELECT i FROM d.PUBLIC.t",
                "CREATE TASK d.PUBLIC.k WAREHOUSE = w SCHEDULE = '1440 MINUTE' AS SELECT 1",
                "CREATE TEMPORARY TABLE d.PUBLIC.mine (i INT)", "SELECT d.PUBLIC.q.NEXTVAL",
                "INSERT INTO d.PUBLIC.t VALUES (1, 'a')", "ALTER DYNAMIC TABLE d.PUBLIC.dt REFRESH",
                "INSERT INTO d.PUBLIC.t VALUES (2, 'b')")) {
            engine.execute(sql, session);
        }
        final Path crashed = dir.resolve("crashed");
        copy(data, crashed);
        engine.shutdown();
        assertFalse(checkpoints(data).isEmpty(), "the stop wrote one");
        for (final Path each : Arrays.asList(data, crashed)) {
            final ConcurrentDatabaseEngine again = start(each, parallelWrites);
            assertEquals(null, again.getEngine().getRestoredData().warning());
            assertEquals("[1] | [2]", answer(again, "SELECT i FROM d.PUBLIC.s ORDER BY i"));
            assertEquals("[1]", answer(again, "SELECT i FROM d.PUBLIC.dt"));
            assertEquals("[2]", answer(again, "SELECT d.PUBLIC.q.NEXTVAL"));
            assertEquals("[suspended]", answer(again, "SHOW TASKS IN SCHEMA d.PUBLIC ->> SELECT \"state\" FROM $1"));
            assertEquals("[DT] | [T]", answer(again, "SHOW TABLES IN SCHEMA d.PUBLIC ->> SELECT \"name\" FROM $1"
                + " ORDER BY 1"));
            again.getEngine().execute("ALTER DYNAMIC TABLE d.PUBLIC.dt REFRESH");
            assertEquals("[1] | [2]", answer(again, "SELECT i FROM d.PUBLIC.dt ORDER BY i"));
        }
    }

    /** Work the log cannot hold waits for a checkpoint, which an open transaction holds off for as long as it lasts. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStopKeepsWhatOnlyACheckpointHolds(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine engine = start(data, parallelWrites);
        final SessionContext session = fill(engine);
        engine.execute("CREATE PROCEDURE d.PUBLIC.p() RETURNS INT LANGUAGE SQL AS $$ BEGIN INSERT INTO d.PUBLIC.t"
            + " VALUES (1, 'kept'); SELECT 1/0; RETURN 1; END $$", session);
        final SessionContext open = engine.getOrCreateSession("two");
        engine.execute("BEGIN", open);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (2, 'open')", open);
        try {
            engine.execute("CALL d.PUBLIC.p()", session);
        } catch (final RuntimeException divided) {
            assertTrue(divided.getMessage().contains("Division by zero"), divided.getMessage());
        }
        assertEquals("1", values(engine));
        assertEquals(Collections.<String>emptyList(), checkpoints(data), "the open transaction holds it off");
        engine.shutdown();
        assertEquals("1", values(start(data, parallelWrites)));
    }

    /**
     * The work of the checkpoint a statement ends with is no work a replay does again: counted as the statement's, it
     * made the next one due long before the log had grown. The clock here stands until the checkpoint is there and
     * then reads an hour, so that whatever is counted from before it to after it is an hour.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCheckpointIsNotCountedAsTheWorkOfItsStatement(final boolean parallelWrites) throws Exception {
        final Path data = dir.resolve("data");
        final ConcurrentDatabaseEngine engine = start(data, parallelWrites);
        final SessionContext session = fill(engine);
        final CheckpointRule rule = new CheckpointRule() {
            @Override
            public long threadWork() {
                return Files.exists(data.resolve("wal-checkpoints").resolve("cp-1")) ? 3_600_000_000_000L : 0L;
            }
        };
        final Field held = DatabaseEngine.class.getDeclaredField("checkpointRule");
        held.setAccessible(true);
        held.set(engine.getEngine(), rule);
        rule.worked(CheckpointRule.LEAST_WORK_NANOS);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1, 'a')", session);
        assertEquals(Collections.singletonList("cp-1"), checkpoints(data), "the statement ends with a checkpoint");
        assertFalse(rule.due(0L), "nothing was logged since");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (2, 'b')", session);
        assertEquals(Collections.singletonList("cp-1"), checkpoints(data));
    }
}
