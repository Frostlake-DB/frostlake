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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static dev.frostlake.persistence.CheckpointEngine.answer;
import static dev.frostlake.persistence.CheckpointEngine.names;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A checkpoint that fails leaves the one before it as the last: the next one writes again what the failed one did, for
 * a place in a file the failed one wrote is none. A restart after either finds every row.
 *
 * <p>The files of the checkpoints are looked into, so the class is embedded-only.
 */
public class WalCheckpointFailureTest {

    private static final String ALL = "SELECT COUNT(*), SUM(i), COUNT_IF(s = 'first'), COUNT_IF(s = 'second') "
        + "FROM d.PUBLIC.t";

    @TempDir
    Path dir;

    private CheckpointEngine files;
    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() throws IOException {
        files = new CheckpointEngine(dir);
        engine = files.start();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT, s VARCHAR)");
        engine.execute("INSERT INTO d.PUBLIC.t SELECT SEQ4(), 'x' FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
        assertEquals(3000, files.checkpoint(engine));
        engine.execute("UPDATE d.PUBLIC.t SET s = 'first' WHERE i < 100");
    }

    @AfterEach
    public void tearDown() {
        files.stopAll();
    }

    /** The next checkpoint writes what the failed one had to and what came after it; a restart after each is whole. */
    private void assertTheNextOnesAreWhole(final int rows) throws IOException {
        assertRestarts("3000, 4498500, 100, 0");
        engine.execute("UPDATE d.PUBLIC.t SET s = 'second' WHERE i = 2000");
        assertEquals(rows, files.checkpoint(engine));
        assertEquals(0, files.checkpoint(engine));
        assertRestarts("3000, 4498500, 100, 1");
    }

    private void assertRestarts(final String expected) throws IOException {
        assertEquals(expected, answer(engine, ALL));
        final Path crashed = Files.createTempDirectory(dir, "crashed");
        final CheckpointEngine again = new CheckpointEngine(DirectoryCopies.copy(files.checkpoints().getParent()
            .resolve("wal.log"), crashed.resolve("wal.log")).getParent());
        DirectoryCopies.copy(files.checkpoints(), again.checkpoints());
        try {
            final DatabaseEngine recovered = again.start();
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertEquals(expected, answer(recovered, ALL));
        } finally {
            again.stopAll();
        }
    }

    @Test
    public void whileItsRowsAreWritten() throws IOException {
        // A directory stands where its file of rows goes.
        final Path inTheWay = Files.createDirectory(files.rows().resolve("r-2.dat"));
        engine.checkpoint();
        assertEquals(Arrays.asList("cp-1", "rows"), names(files.checkpoints()));
        assertTrue(Files.isDirectory(inTheWay), "what the engine did not write stays");
        Files.delete(inTheWay);
        assertTheNextOnesAreWhole(101);
    }

    @Test
    public void afterItsRowsAreWritten() throws IOException {
        final Path inTheWay = Files.createDirectories(files.checkpoints().resolve("cp-2").resolve("state.tmp"));
        engine.checkpoint();
        assertEquals(Arrays.asList("r-1.dat"), names(files.rows()), "its rows are let go");
        Files.delete(inTheWay);
        assertTheNextOnesAreWhole(101);
    }

    @Test
    public void atTheLogsMarker() throws IOException, ReflectiveOperationException {
        failTheNextAppend();
        engine.checkpoint();
        assertEquals(Arrays.asList("cp-1", "rows"), names(files.checkpoints()));
        assertEquals(Arrays.asList("r-1.dat"), names(files.rows()));
        assertTheNextOnesAreWhole(101);
    }

    @Test
    public void whileTheLogIsCut() throws IOException {
        // The log names it by then: it is the last one, and only what is behind it stays longer.
        final Path inTheWay = Files.createDirectories(dir.resolve("wal.log").resolve("log.compact"));
        engine.checkpoint();
        assertEquals(Arrays.asList("cp-1", "cp-2", "rows"), names(files.checkpoints()));
        assertRestarts("3000, 4498500, 100, 0");
        Files.delete(inTheWay);
        engine.execute("UPDATE d.PUBLIC.t SET s = 'second' WHERE i = 2000");
        engine.checkpoint();
        assertEquals(1, CheckpointEngine.rowsIn(files.rows().resolve("r-3.dat")));
        assertEquals(Arrays.asList("cp-3", "rows"), names(files.checkpoints()));
        assertRestarts("3000, 4498500, 100, 1");
    }

    /** Makes the engine's log refuse one record, as a disk that has no room does. */
    private void failTheNextAppend() throws ReflectiveOperationException {
        final Field log = DatabaseEngine.class.getDeclaredField("wal");
        log.setAccessible(true);
        final Field out = WriteAheadLog.class.getDeclaredField("out");
        out.setAccessible(true);
        out.set(log.get(engine), new DataOutputStream(new OutputStream() {
            @Override
            public void write(final int one) throws IOException {
                throw new IOException("no room");
            }
        }));
    }
}
