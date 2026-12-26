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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a clean-up of checkpoints deletes: files of the engine's own names, and nothing through a link. */
public class CheckpointFilesTest {

    @TempDir
    Path dir;

    private static void file(final Path path) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, new byte[] {1});
    }

    @Test
    public void rowFilesOfOtherNamesStay() throws IOException {
        final Path rows = dir.resolve("rows");
        for (final String name : new String[] {"r-1.dat", "r-2.dat", "r-30.dat", "r-.dat", "r-2.dat.bak", "ar-2.dat",
            "r-2x.dat", "r-9999999999999999999999.dat", "notes.txt"}) {
            file(rows.resolve(name));
        }
        file(rows.resolve("r-4.dat").resolve("held"));
        final Path outside = dir.resolve("outside.dat");
        file(outside);
        Files.createSymbolicLink(rows.resolve("r-5.dat"), outside);
        assertEquals(30L, CheckpointFiles.highestRowFile(dir));
        CheckpointFiles.deleteRowFilesBut(dir, Collections.singleton(Long.valueOf(2)));
        assertEquals(Arrays.asList("ar-2.dat", "notes.txt", "r-.dat", "r-2.dat", "r-2.dat.bak", "r-2x.dat", "r-4.dat",
            "r-5.dat", "r-9999999999999999999999.dat"), CheckpointEngine.names(rows));
        assertTrue(Files.exists(outside));
    }

    @Test
    public void theRowsOfALinkedDirectoryStay() throws IOException {
        file(dir.resolve("elsewhere").resolve("r-1.dat"));
        Files.createSymbolicLink(dir.resolve("rows"), dir.resolve("elsewhere"));
        CheckpointFiles.deleteRowFilesBut(dir, Collections.<Long>emptySet());
        assertTrue(Files.exists(dir.resolve("elsewhere").resolve("r-1.dat")));
    }

    @Test
    public void aCheckpointOfEitherFormIsDeletedWhole() throws IOException {
        file(dir.resolve("cp-1").resolve("state"));
        file(dir.resolve("cp-1").resolve("state.tmp"));
        file(dir.resolve("cp-2").resolve("catalog.dat"));
        file(dir.resolve("cp-2").resolve("tables").resolve("t-1f.dat"));
        file(dir.resolve("cp-2").resolve("tables").resolve("D_S_T.dat"));
        file(dir.resolve("cp-2").resolve("tables").resolve("shadowed").resolve("t-1f.dat"));
        CheckpointFiles.deleteCheckpoint(dir.resolve("cp-1"));
        CheckpointFiles.deleteCheckpoint(dir.resolve("cp-2"));
        assertEquals(Collections.emptyList(), CheckpointEngine.names(dir));
    }

    @Test
    public void aCheckpointThatHoldsMoreKeepsIt() throws IOException {
        file(dir.resolve("cp-1").resolve("state"));
        file(dir.resolve("cp-1").resolve("notes.txt"));
        file(dir.resolve("cp-1").resolve("tables").resolve("notes.txt"));
        CheckpointFiles.deleteCheckpoint(dir.resolve("cp-1"));
        assertEquals(Arrays.asList("notes.txt", "tables"), CheckpointEngine.names(dir.resolve("cp-1")));
        assertFalse(CheckpointFiles.isWhole(dir.resolve("cp-1")));
        file(dir.resolve("cp-old").resolve("state"));
        CheckpointFiles.deleteCheckpoint(dir.resolve("cp-old"));
        assertTrue(CheckpointFiles.isWhole(dir.resolve("cp-old")), "no name of the engine's");
        Files.createSymbolicLink(dir.resolve("cp-7"), dir.resolve("cp-old"));
        CheckpointFiles.deleteCheckpoint(dir.resolve("cp-7"));
        assertTrue(CheckpointFiles.isWhole(dir.resolve("cp-old")));
    }
}
