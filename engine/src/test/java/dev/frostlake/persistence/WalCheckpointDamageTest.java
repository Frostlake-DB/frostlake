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
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static dev.frostlake.persistence.CheckpointEngine.answer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A start on a directory whose checkpoint is damaged - a file of rows missing, cut short, or with one byte changed, or
 * the state so - is refused in one line that names the file, and changes nothing.
 *
 * <p>The files of the checkpoints are looked into, so the class is embedded-only.
 */
public class WalCheckpointDamageTest {

    @TempDir
    Path dir;

    private Path data;
    private Path rows;
    private Path state;

    @BeforeEach
    public void setUp() {
        data = dir.resolve("data");
        rows = data.resolve("wal-checkpoints").resolve("rows").resolve("r-1.dat");
        state = data.resolve("wal-checkpoints").resolve("cp-1").resolve("state");
        final DatabaseEngine engine = start();
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT, s VARCHAR)");
            engine.execute("INSERT INTO d.PUBLIC.t SELECT SEQ4(), 'x' FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
            engine.checkpoint();
        } finally {
            engine.shutdown();
        }
    }

    private DatabaseEngine start() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DATA_DIRECTORY, data.toString());
        return new DatabaseEngine(config);
    }

    private void assertRefused(final String why) throws IOException {
        final Map<String, String> before = DirectoryCopies.contents(data);
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                start();
            }
        });
        assertEquals("The data directory " + data + " cannot be restored: The checkpoint snapshot cp-1 could not be"
            + " restored: " + why + ". Nothing was changed. Bring the directory back from a copy, or start with"
            + " durability.walReplayStrict=false to go on without what the checkpoint held.", refused.getMessage());
        assertEquals(before, DirectoryCopies.contents(data));
    }

    private static void change(final Path file, final int at) throws IOException {
        final byte[] bytes = Files.readAllBytes(file);
        bytes[at] ^= 1;
        Files.write(file, bytes);
    }

    private static void cut(final Path file, final int by) throws IOException {
        final byte[] bytes = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(bytes, bytes.length - by));
    }

    @Test
    public void aMissingFileOfRows() throws IOException {
        Files.move(rows, dir.resolve("r-1.dat"));
        assertRefused("its file of rows " + rows + " is missing");
        Files.move(dir.resolve("r-1.dat"), rows);
        final DatabaseEngine engine = start();
        try {
            assertEquals("3000", answer(engine, "SELECT COUNT(*) FROM d.PUBLIC.t"));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aFileOfRowsCutShort() throws IOException {
        final long last = Files.size(rows);
        cut(rows, 1);
        final CheckpointState read = state();
        WrittenFrame behind = null;
        for (final WrittenFrame frame : read.frames.values()) {
            if (frame.offset + RowFilesWriter.FRAME_HEAD + frame.length == last) {
                behind = frame;
            }
        }
        assertEquals(3000 % 1024, behind.rows);
        assertRefused("its file of rows " + rows + " is damaged at byte " + behind.offset);
    }

    @Test
    public void aByteOfTheRowsChanged() throws IOException {
        final int head = RowFilesWriter.head(1L).length;
        change(rows, head + RowFilesWriter.FRAME_HEAD + 5000);
        assertRefused("its file of rows " + rows + " is damaged at byte " + head);
    }

    @Test
    public void aFileOfRowsThatIsNone() throws IOException {
        change(rows, 0);
        assertRefused("its file " + rows + " holds no rows of a checkpoint");
    }

    @Test
    public void aByteOfTheStateChanged() throws IOException {
        for (final int at : new int[] {0, 20, (int) Files.size(state) / 2, (int) Files.size(state) - 1}) {
            change(state, at);
            assertRefused("its state file " + state + " is damaged");
            change(state, at);
        }
        cut(state, 1);
        assertRefused("its state file " + state + " is damaged");
        Files.write(state, new byte[0]);
        assertRefused("its state file " + state + " is damaged");
    }

    @Test
    public void aMissingState() throws IOException {
        Files.move(state, dir.resolve("state"));
        assertRefused("its state file " + state + " is missing");
    }

    private CheckpointState state() throws IOException {
        try {
            return CheckpointState.read(state.getParent());
        } catch (final ClassNotFoundException unknown) {
            throw new IOException(unknown);
        }
    }
}
