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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * A save is whole or it is not there: each goes into a generation of the data directory that becomes the current
 * one only when all of it is written. What a crash in the middle of a save leaves - a half-written generation, a
 * truncated table file in it - does not keep the engine from starting on the save before it, rows and catalog
 * together; a save that fails leaves the one before it current; and a directory written before there were
 * generations is read and moved to one.
 */
public class SnapshotGenerationTest {

    @TempDir
    private Path dataDir;

    private EngineConfig config;

    @BeforeEach
    public void configure() {
        config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, dataDir.toString());
        config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
    }

    private void firstSave() {
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.execute("CREATE DATABASE GEN_DB");
        engine.execute("CREATE TABLE GEN_DB.PUBLIC.A (N INT)");
        engine.execute("CREATE TABLE GEN_DB.PUBLIC.B (N INT)");
        engine.execute("INSERT INTO GEN_DB.PUBLIC.A VALUES (1), (2)");
        engine.execute("INSERT INTO GEN_DB.PUBLIC.B VALUES (3)");
        engine.shutdown();
    }

    private static long sum(final DatabaseEngine engine, final String table) {
        final ExecutionResult result = engine.execute("SELECT SUM(N) FROM GEN_DB.PUBLIC." + table);
        return ((Number) result.getResultSets().get(0).getRows().get(0).getValue(0)).longValue();
    }

    private List<String> entries() throws IOException {
        final List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> listed = Files.newDirectoryStream(dataDir)) {
            for (final Path entry : listed) {
                names.add(entry.getFileName().toString());
            }
        }
        Collections.sort(names);
        return names;
    }

    private String current() throws IOException {
        return new String(Files.readAllBytes(dataDir.resolve("CURRENT")), StandardCharsets.UTF_8);
    }

    @Test
    public void aSaveIsAGenerationAndTheOneBeforeItIsDeleted() throws IOException {
        firstSave();
        assertEquals("gen-000001", current());
        assertTrue(Files.isRegularFile(dataDir.resolve("gen-000001").resolve("catalog.dat")));
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.execute("INSERT INTO GEN_DB.PUBLIC.A VALUES (10)");
        engine.shutdown();
        assertEquals("gen-000002", current());
        assertFalse(Files.exists(dataDir.resolve("gen-000001")), "the save before it is deleted");
        final DatabaseEngine reopened = new DatabaseEngine(config);
        try {
            assertEquals(13, sum(reopened, "A"));
            assertEquals(3, sum(reopened, "B"));
        } finally {
            reopened.shutdown();
        }
    }

    @Test
    public void whatACrashInASaveLeftDoesNotKeepTheEngineFromStarting() throws IOException {
        firstSave();
        // A save that was killed between two table files: one written short, the catalog not yet there.
        final Path torn = Files.createDirectories(dataDir.resolve("gen-000002").resolve("tables"));
        Files.write(torn.resolve("half-written.dat"), new byte[] {(byte) 0xAC, (byte) 0xED, 0, 5, 1});
        Files.write(dataDir.resolve("CURRENT.tmp"), "gen-000002".getBytes(StandardCharsets.UTF_8));

        final DatabaseEngine engine = new DatabaseEngine(config);
        assertEquals(3, sum(engine, "A"));
        assertEquals(3, sum(engine, "B"));
        engine.execute("INSERT INTO GEN_DB.PUBLIC.B VALUES (4)");
        engine.shutdown();
        assertEquals("gen-000003", current(), "a number the interrupted save took is not taken again");
        assertFalse(Files.exists(dataDir.resolve("gen-000002")), "what the interrupted save left is cleared");
        assertFalse(Files.exists(dataDir.resolve("gen-000001")));
    }

    @Test
    public void aSaveThatFailsLeavesTheOneBeforeItCurrent() throws IOException {
        firstSave();
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.execute("INSERT INTO GEN_DB.PUBLIC.A VALUES (100)");
        // A file stands where the next generation's directory goes, so the save cannot be written.
        final Path inTheWay = dataDir.resolve("gen-000002");
        Files.write(inTheWay, new byte[] {1});
        final PersistenceManager manager = new PersistenceManager(config);
        assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                manager.saveCatalog(engine.getCatalog(), engine.getStorageEngine());
            }
        });
        assertEquals("gen-000001", current());
        final DatabaseEngine reopened = new DatabaseEngine(config);
        try {
            assertEquals(3, sum(reopened, "A"), "the save before the failed one is what loads");
        } finally {
            Files.delete(inTheWay);
            reopened.shutdown();
            engine.shutdown();
        }
    }

    @Test
    public void aSaveThatFailsAfterItsFirstFilesLeavesTheOneBeforeItCurrent() throws IOException {
        firstSave();
        final DatabaseEngine engine = new DatabaseEngine(config);
        engine.execute("INSERT INTO GEN_DB.PUBLIC.A VALUES (100)");
        engine.execute("INSERT INTO GEN_DB.PUBLIC.B VALUES (200)");
        // A value no table file holds: the save is begun, and fails where it reaches this row.
        final TableStorage unwritable = engine.getStorageEngine().getTableStorage("GEN_DB.PUBLIC.B");
        unwritable.insert(new Row(new Object()));
        final PersistenceManager manager = new PersistenceManager(config);
        try {
            assertThrows(IOException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    manager.saveCatalog(engine.getCatalog(), engine.getStorageEngine());
                }
            });
            assertTrue(Files.isDirectory(dataDir.resolve("gen-000002")), "the save was begun");
            assertEquals("gen-000001", current());
            assertTrue(Files.isRegularFile(dataDir.resolve("gen-000001").resolve("catalog.dat")));
            final DatabaseEngine reopened = new DatabaseEngine(config);
            try {
                assertEquals(3, sum(reopened, "A"), "the save before the failed one is what loads");
                assertEquals(3, sum(reopened, "B"));
            } finally {
                reopened.shutdown();
            }
        } finally {
            engine.execute("TRUNCATE TABLE GEN_DB.PUBLIC.B");
            engine.shutdown();
        }
    }

    @Test
    public void aDirectoryWrittenBeforeGenerationsIsReadAndMovedToOne() throws IOException {
        firstSave();
        final Path generation = dataDir.resolve("gen-000001");
        Files.move(generation.resolve("catalog.dat"), dataDir.resolve("catalog.dat"), StandardCopyOption.ATOMIC_MOVE);
        Files.move(generation.resolve("tables"), dataDir.resolve("tables"), StandardCopyOption.ATOMIC_MOVE);
        Files.delete(generation);
        Files.delete(dataDir.resolve("CURRENT"));

        final DatabaseEngine engine = new DatabaseEngine(config);
        assertEquals(3, sum(engine, "A"));
        engine.shutdown();
        assertEquals("gen-000001", current());
        assertFalse(Files.exists(dataDir.resolve("catalog.dat")), "the former save is deleted after the switch");
        assertFalse(Files.exists(dataDir.resolve("tables")));
        assertTrue(entries().contains("gen-000001"));
    }

    @Test
    public void aCurrentThatNamesNoSaveStopsTheEngine() throws IOException {
        firstSave();
        Files.write(dataDir.resolve("CURRENT"), "gen-000042".getBytes(StandardCharsets.UTF_8));
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                new DatabaseEngine(config);
            }
        });
        assertTrue(String.valueOf(refused.getCause().getMessage()).contains("gen-000042"),
            String.valueOf(refused.getCause().getMessage()));
    }
}
