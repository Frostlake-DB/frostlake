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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A directory's entries are forced to disk where the filesystem forces directories, and a force that fails there is
 * raised: the file just created or renamed may not be on the disk. A filesystem that forces no directory, and a
 * platform that opens none for it, are passed over, so the engine saves and logs on them as before.
 */
public class DirectoryForceFailureTest {

    /** A directory of a filesystem that opens its directories and forces none of them. */
    private static final Path UNFORCED = Paths.get("/proc/self");

    @TempDir
    Path dir;

    @Test
    public void aFailedForceIsRaisedOnAFilesystemThatForcesDirectories() throws IOException {
        assumeTrue(DurableFiles.syncDirectory(dir), "the filesystem forces a directory's entries");
        final IOException disk = new IOException("Input/output error");
        final IOException raised = assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                DurableFiles.notForced(dir, disk);
            }
        });
        assertEquals("Could not force directory " + dir + " to disk (Input/output error): a file created in it or"
            + " renamed into it may be lost if the machine stops", raised.getMessage());
        assertSame(disk, raised.getCause());
        // A directory made since, on the filesystem that forced the other one, is judged as that one is.
        final Path made = Files.createDirectories(dir.resolve("made").resolve("since"));
        assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                DurableFiles.notForced(made, disk);
            }
        });
        // And is forced as ever while the disk works.
        assertTrue(DurableFiles.syncDirectory(made));
    }

    @Test
    public void aFilesystemThatForcesNoDirectoryIsPassedOver() throws IOException {
        assumeTrue(Files.isDirectory(UNFORCED), "the platform has a filesystem that forces no directory");
        assumeFalse(DurableFiles.syncDirectory(UNFORCED), "that filesystem forces no directory");
        // However often it is asked, and whatever the platform calls its refusal.
        assertFalse(DurableFiles.syncDirectory(UNFORCED));
        assertFalse(DurableFiles.notForced(UNFORCED, new IOException("Invalid argument")));
        assertFalse(DurableFiles.notForced(UNFORCED, new IOException("Input/output error")));
        // What another filesystem forces meanwhile changes nothing for this one.
        assumeTrue(DurableFiles.syncDirectory(dir), "the filesystem forces a directory's entries");
        assertFalse(DurableFiles.syncDirectory(UNFORCED));
    }

    @Test
    public void aDirectoryThatDoesNotOpenIsPassedOver() throws IOException {
        assertFalse(DurableFiles.syncDirectory(dir.resolve("missing")));
        assertFalse(DurableFiles.syncDirectory(null));
    }

    @Test
    public void anEngineSavesAndRestoresWhereDirectoriesAreForced() throws IOException {
        final Path data = dir.resolve("data");
        Files.createDirectories(data.resolve("stages"));
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        cfg.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        final DatabaseEngine first = new DatabaseEngine(cfg);
        first.execute("CREATE DATABASE d");
        first.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        first.execute("INSERT INTO d.PUBLIC.t VALUES (1), (2)");
        first.shutdown();
        final DatabaseEngine second = new DatabaseEngine(cfg);
        try {
            assertEquals("3", String.valueOf(second.executeQuery("SELECT SUM(i) FROM d.PUBLIC.t").getRows().get(0)
                .getValue(0)));
        } finally {
            second.shutdown();
        }
    }
}
