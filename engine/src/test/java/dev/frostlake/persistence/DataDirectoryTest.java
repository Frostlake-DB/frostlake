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

import dev.frostlake.BuildInfo;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.jdbc.DatabaseDriver;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One setting names the directory an engine keeps its data in: what it configures, what it says of a directory it
 * cannot use, with nothing written there, and that the embedded JDBC URL reads and writes the same directory.
 */
public class DataDirectoryTest {

    @TempDir
    Path dir;

    private final List<DatabaseEngine> running = new ArrayList<DatabaseEngine>();

    @AfterEach
    public void tearDown() {
        for (final DatabaseEngine engine : running) {
            engine.shutdown();
        }
    }

    private static EngineConfig config(final Path data) {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DATA_DIRECTORY, data.toString());
        return new EngineConfig(settings);
    }

    private DatabaseEngine start(final Path data) {
        final DatabaseEngine engine = new DatabaseEngine(config(data));
        running.add(engine);
        return engine;
    }

    /** The message an engine does not start on a directory with, which it leaves as it was. */
    private String refusal(final Path data) throws IOException {
        final List<String> before = entries(data);
        final String message = assertThrows(DataDirectoryException.class, new Executable() {
            @Override
            public void execute() {
                start(data);
            }
        }).getMessage();
        assertEquals(before, entries(data), "nothing is written into a refused directory");
        return message;
    }

    /** The message a server's look at a directory ends with. */
    private static String foreign(final Path data) {
        return assertThrows(DataDirectoryException.class, new Executable() {
            @Override
            public void execute() {
                DataDirectory.requireOwn(config(data));
            }
        }).getMessage();
    }

    private static List<String> entries(final Path directory) throws IOException {
        final List<String> names = new ArrayList<String>();
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                for (final Path entry : entries) {
                    names.add(entry.getFileName().toString());
                }
            }
        }
        names.sort(null);
        return names;
    }

    private static String count(final DatabaseEngine engine) {
        return String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t").getRows().get(0).getValue(0));
    }

    private static void fill(final DatabaseEngine engine) {
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1), (2), (3)");
    }

    @Test
    public void aMissingDirectoryIsMadeAndItsDataComesBack() {
        final Path data = dir.resolve("a").resolve("b");
        final DatabaseEngine first = start(data);
        assertEquals("Data directory " + data + ": nothing to restore yet; what is committed from now on is kept"
            + " there", first.getRestoredData().summary());
        assertNull(first.getRestoredData().warning());
        assertTrue(first.getConfig().isWalEnabled());
        assertTrue(first.getConfig().isWalCheckpointAuto());
        fill(first);
        first.checkpoint();
        first.execute("INSERT INTO d.PUBLIC.t VALUES (4)");
        first.shutdown();
        final DatabaseEngine second = start(data);
        assertEquals("4", count(second));
        final String told = second.getRestoredData().summary();
        assertTrue(told.matches("Data directory " + data + ": restored 1 table with 4 rows in \\d+\\.\\d s, from"
            + " checkpoint cp-\\d+ and [01] log records?"), told);
    }

    @Test
    public void anEngineWithoutTheSettingRestoresNothing() {
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(new Properties()));
        running.add(engine);
        assertNull(engine.getRestoredData());
        assertFalse(engine.getConfig().isWalEnabled());
        assertFalse(engine.getConfig().isWalCheckpointAuto());
    }

    @Test
    public void aCloneOfAnEngineKeepsNothingInItsDirectory() throws Exception {
        final DatabaseEngine engine = start(dir.resolve("data"));
        fill(engine);
        final DatabaseEngine clone = engine.cloneInstance();
        running.add(clone);
        assertEquals("3", count(clone));
        assertNull(clone.getConfig().getDataDirectory());
        assertFalse(clone.getConfig().isWalEnabled());
    }

    @Test
    public void aDirectoryIsOneEngines() throws IOException {
        final Path data = dir.resolve("data");
        final DatabaseEngine first = start(data);
        assertEquals("Data directory " + data + " is already open in this process. Connections of one"
            + " jdbc:frostlake:file: URL share it; any other engine needs a directory of its own.", refusal(data));
        first.shutdown();
        start(data);
    }

    @Test
    public void aFileIsNoDirectory() throws IOException {
        final Path file = Files.writeString(dir.resolve("file"), "text");
        assertEquals("The data directory " + file + " is a file, not a directory.", refusal(file));
        assertEquals("The data directory " + file.resolve("x") + " does not exist and cannot be created:"
            + " FileSystemException: " + file.resolve("x") + ": Not a directory", refusal(file.resolve("x")));
    }

    @Test
    public void aDirectoryThatCannotBeWrittenIsRefused() throws IOException {
        final Path data = Files.createDirectory(dir.resolve("data"));
        assumeTrue(data.toFile().setWritable(false) && !Files.isWritable(data), "the user can be kept from writing");
        try {
            assertEquals("The data directory " + data + " cannot be read and written by the user "
                + System.getProperty("user.name") + ", whom the engine runs as.", refusal(data));
        } finally {
            assertTrue(data.toFile().setWritable(true));
        }
    }

    @Test
    public void aServerTakesNoDirectoryOfSomethingElse() throws IOException {
        final Path data = Files.createDirectory(dir.resolve("photos"));
        Files.writeString(data.resolve("beach.jpg"), "x");
        assertEquals("The directory " + data + " holds beach.jpg and no Frostlake data: nothing was written into it."
            + " Name an empty directory, one that does not exist yet, or one a Frostlake engine wrote.", foreign(data));
        assertEquals("[beach.jpg]", entries(data).toString());
    }

    @Test
    public void whatStandsInAnEmptyDirectoryKeepsNoServerOut() throws IOException {
        final Path data = Files.createDirectories(dir.resolve("volume").resolve("lost+found")).getParent();
        Files.writeString(data.resolve(".gitkeep"), "");
        DataDirectory.requireOwn(config(data));
        DataDirectory.requireOwn(config(dir.resolve("missing")));
        final DatabaseEngine engine = start(data);
        fill(engine);
        engine.shutdown();
        // Beside a log, other files are nobody's business.
        Files.writeString(data.resolve("notes.txt"), "x");
        DataDirectory.requireOwn(config(data));
        assertEquals("3", count(start(data)));
    }

    /** A first start in a directory that holds something takes no copy of the stages all engines once shared. */
    @Test
    public void aFirstStartTakesNoStagesOfOthers() throws IOException {
        final Path data = Files.createDirectory(dir.resolve("data"));
        Files.writeString(data.resolve(".gitkeep"), "");
        start(data);
        assertEquals("[]", entries(data.resolve("stages")).toString());
    }

    @Test
    public void aLogThatIsNoneIsRefused() throws IOException {
        final Path data = Files.createDirectory(dir.resolve("data"));
        Files.writeString(data.resolve("wal.log"), "2026-01-01 started\n");
        assertEquals("The directory " + data + " is no Frostlake data directory: its wal.log is not a write-ahead log of"
            + " Frostlake. Nothing was changed.", refusal(data));
    }

    @Test
    public void whatALaterVersionWroteIsRefused() throws IOException {
        final Path data = Files.createDirectory(dir.resolve("data"));
        final Path log = data.resolve("wal.log");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(log))) {
            out.writeInt(0x53465731);
            out.writeByte(WriteAheadLog.newestVersion() + 1);
            out.writeLong(0L);
            out.writeUTF("9.1.0");
        }
        final String here = "; this is Frostlake " + BuildInfo.version() + ", which reads up to ";
        final String end = ". Start it with the version that wrote it or a later one. Nothing was changed.";
        assertEquals("The data directory " + data + " has a write-ahead log of version "
            + (WriteAheadLog.newestVersion() + 1) + ", written by Frostlake 9.1.0" + here
                + "version " + WriteAheadLog.newestVersion() + end,
            refusal(data));
        Files.writeString(data.resolve(DataDirectory.LAYOUT_FILE), "layout=2\nversion=9.1.0\n");
        assertEquals("The data directory " + data + " has layout 2, written by Frostlake 9.1.0" + here + "layout 1" + end,
            refusal(data));
        Files.writeString(data.resolve(DataDirectory.LAYOUT_FILE), "version=9.1.0\n");
        assertEquals("The data directory " + data + " does not say which layout it has: its frostlake-data.properties"
            + " holds no layout number. Nothing was changed.", refusal(data));
    }

    @Test
    public void theDirectorySaysItsLayoutAndVersion() throws IOException {
        final Path data = dir.resolve("data");
        start(data);
        assertEquals("# Frostlake data directory\nlayout=1\nversion=" + BuildInfo.version() + "\n",
            Files.readString(data.resolve("frostlake-data.properties"), StandardCharsets.UTF_8));
    }

    @Test
    public void aDirectoryKeptBySnapshotsIsNotStartedEmpty() throws Exception {
        final Path data = dir.resolve("data");
        final String url = "jdbc:frostlake:file:" + data;
        execute(url + "?wal=false", "CREATE DATABASE d", "CREATE TABLE d.PUBLIC.t AS SELECT 1 AS i");
        DatabaseDriver.closeFileEngine(data.toString());
        final String refused = "The data directory " + data + " was written by snapshot persistence and has no"
            + " write-ahead log, so an engine that keeps one would start without its data. Open it with"
            + " persistence.enabled=true and persistence.directory=" + data + ", or as " + url + "?wal=false, or name"
            + " another directory. Nothing was changed.";
        assertEquals(refused, refusal(data));
        assertEquals(refused, foreign(data));
        final SQLException byUrl = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                DriverManager.getConnection(url);
            }
        });
        assertEquals("Failed to open file-backed connection: " + refused, byUrl.getMessage());
        execute(url + "?wal=false", "INSERT INTO d.PUBLIC.t VALUES (2)");
        DatabaseDriver.closeFileEngine(data.toString());
    }

    @Test
    public void checkpointsWithoutTheirLogAreNotStartedEmpty() throws IOException {
        final Path data = dir.resolve("data");
        final DatabaseEngine engine = start(data);
        fill(engine);
        engine.checkpoint();
        engine.shutdown();
        final Path log = data.resolve("wal.log");
        Files.move(log, dir.resolve("wal.log"));
        assertEquals("The data directory " + data + " holds the checkpoint cp-1 and no wal.log, which says what to"
            + " restore: the directory was copied or restored in part. Bring its wal.log back, or name another"
            + " directory. Nothing was changed.", refusal(data));
        Files.move(dir.resolve("wal.log"), log);
        assertEquals("3", count(start(data)));
    }

    @Test
    public void aCheckpointThatCannotBeReadStopsTheStartUnlessToldOtherwise() throws IOException {
        final Path data = dir.resolve("data");
        final DatabaseEngine engine = start(data);
        fill(engine);
        engine.checkpoint();
        engine.shutdown();
        final Path state = data.resolve("wal-checkpoints").resolve("cp-1").resolve("state");
        Files.move(state, dir.resolve("state"));
        assertEquals("The data directory " + data + " cannot be restored: The checkpoint snapshot cp-1 could not be"
            + " restored: its state file " + state + " is missing. Nothing was changed. Bring the directory back from"
            + " a copy, or start with durability.walReplayStrict=false to go on without what the checkpoint held.",
            refusal(data));
        final EngineConfig lenient = config(data);
        lenient.setProperty(EngineConfig.PROP_DURABILITY_WAL_REPLAY_STRICT, "false");
        final DatabaseEngine without = new DatabaseEngine(lenient);
        running.add(without);
        assertEquals("Data directory " + data + ": 1 failure while restoring, and what failed is not part of the data"
            + " served; the first: record -1: The checkpoint snapshot cp-1 could not be restored: its state file "
            + state + " is missing", without.getRestoredData().warning());
        without.shutdown();
        Files.move(dir.resolve("state"), state);
        assertEquals("3", count(start(data)));
    }

    /** What contradicts the directory is judged where an application names it in its configuration too. */
    @Test
    public void anEnginesOwnConfigurationIsHeldToTheSameRule() {
        final Path data = dir.resolve("data");
        final EngineConfig both = config(data);
        both.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        final DataDirectoryException refused = assertThrows(DataDirectoryException.class, new Executable() {
            @Override
            public void execute() {
                running.add(new DatabaseEngine(both));
            }
        });
        assertEquals("data.directory=" + data + " and persistence.enabled=true contradict each other: a data directory"
            + " is kept by a write-ahead log, not by periodic snapshots. Remove one of them.", refused.getMessage());
        assertFalse(Files.exists(data));
    }

    @Test
    public void theEnvironmentsDirectoryIsTheSameOrRefused() {
        final Path data = dir.resolve("data");
        final EngineConfig config = config(data);
        DataDirectory.requireNoContradiction(config, "--data x", data.toString(), null);
        DataDirectory.requireNoContradiction(config, "--data x", data.toString(), " ");
        DataDirectory.requireNoContradiction(config, "--data x", data.toString(), data + File.separator);
        assertEquals("--data x and the environment variable SQL_ENGINE_DATA_DIR=/data contradict each other: they name"
            + " different directories. Remove one of them.", assertThrows(DataDirectoryException.class,
            new Executable() {
                @Override
                public void execute() {
                    DataDirectory.requireNoContradiction(config, "--data x", data.toString(), "/data");
                }
            }).getMessage());
        // A configuration that says where the data is does not ask the environment.
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        DataDirectory.requireNoContradiction(config, "--data x", data.toString(), "/data");
    }

    private static void execute(final String url, final String... statements) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            for (final String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    @Test
    public void theEmbeddedUrlAndTheSettingOpenEachOthersDirectories() throws Exception {
        final Path data = dir.resolve("data");
        final DatabaseEngine engine = start(data);
        fill(engine);
        engine.execute("CREATE STAGE d.PUBLIC.st");
        engine.shutdown();
        final String url = "jdbc:frostlake:file:" + data;
        try {
            execute(url, "INSERT INTO d.PUBLIC.t VALUES (4)");
            final DatabaseEngine shared;
            try (Connection connection = DriverManager.getConnection(url)) {
                shared = connection.unwrap(DatabaseEngine.class);
            }
            assertTrue(shared.getConfig().isWalCheckpointAuto());
            assertEquals(data.toString(), shared.getConfig().getDataDirectory());
        } finally {
            DatabaseDriver.closeFileEngine(data.toString());
        }
        final DatabaseEngine again = start(data);
        assertEquals("4", count(again));
        assertEquals(1, again.executeQuery("SHOW STAGES IN SCHEMA d.PUBLIC").getRows().size());
    }
}
