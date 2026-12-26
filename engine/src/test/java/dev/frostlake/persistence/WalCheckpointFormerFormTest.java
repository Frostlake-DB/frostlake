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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static dev.frostlake.persistence.CheckpointEngine.answer;
import static dev.frostlake.persistence.CheckpointEngine.names;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A directory a former version left, whose checkpoint holds every table in a file of its own, opens as it is and stays
 * as it is until the first checkpoint, which writes it in this version's form and gives the log its number.
 *
 * <p>The files of the checkpoints are looked into, so the class is embedded-only.
 */
public class WalCheckpointFormerFormTest {

    @TempDir
    Path dir;

    private CheckpointEngine files;

    @AfterEach
    public void tearDown() {
        files.stopAll();
    }

    private Path log() {
        return WriteAheadLog.fileOf(dir.resolve("wal.log"));
    }

    private int version() throws IOException {
        return Files.readAllBytes(log())[Integer.BYTES];
    }

    @Test
    public void itIsConvertedByTheFirstCheckpointAlone() throws IOException {
        files = new CheckpointEngine(dir);
        DatabaseEngine engine = files.start();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1), (2)");
        engine.execute("CREATE TABLE d.PUBLIC.gone (i INT)");
        engine.execute("INSERT INTO d.PUBLIC.gone VALUES (7)");
        engine.execute("DROP TABLE d.PUBLIC.gone");
        engine.checkpoint();
        // As the version before wrote it.
        final Path checkpoint = files.checkpoints().resolve("cp-1");
        Files.delete(checkpoint.resolve("state"));
        Files.delete(files.rows().resolve("r-1.dat"));
        Files.delete(files.rows());
        engine.checkpointStateTo(checkpoint);
        engine.shutdown();
        try (RandomAccessFile header = new RandomAccessFile(log().toFile(), "rw")) {
            header.seek(Integer.BYTES);
            header.writeByte(10);
        }
        final Map<String, String> before = DirectoryCopies.contents(files.checkpoints());
        engine = files.start();
        assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
        assertEquals("1 | 2", answer(engine, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (3)");
        assertEquals(before, DirectoryCopies.contents(files.checkpoints()));
        assertEquals(10, version());
        assertEquals(4, files.checkpoint(engine), "every row, the dropped table's too");
        assertEquals(11, version());
        assertEquals(Arrays.asList("cp-2", "rows"), names(files.checkpoints())
            .subList(names(files.checkpoints()).size() - 2, names(files.checkpoints()).size()));
        engine = files.start();
        assertEquals("1 | 2 | 3", answer(engine, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("UNDROP TABLE gone");
        assertEquals("7", answer(engine, "SELECT i FROM gone"));
    }
}
