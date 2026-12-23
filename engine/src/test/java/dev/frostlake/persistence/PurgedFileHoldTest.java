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
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hold a purge keeps its files in until a checkpoint holds their load: a recovery puts back only what a checkpoint
 * of a later generation does not hold, never over a file staged since, and a replayed purge takes back only what the
 * recovery put back. A file the hold cannot take stays on its stage, and the hold keeps no half of its entry.
 */
public class PurgedFileHoldTest {

    @TempDir
    Path dir;

    private Path staged(final String name, final String content) throws IOException {
        final Path file = Files.createDirectories(dir.resolve("stage")).resolve(name);
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static String read(final Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    @Test
    public void aRecoveryPutsBackWhatTheCheckpointItStartsFromDoesNotHold() throws IOException {
        final PurgedFileHold hold = new PurgedFileHold(dir.resolve("hold"));
        final Path before = staged("before.csv", "1");
        final Path after = staged("after.csv", "2");
        hold.setGeneration(3);
        hold.hold(before);
        hold.setGeneration(4);
        hold.hold(after);
        assertFalse(Files.exists(before));
        assertFalse(Files.exists(after));
        // Recovering from cp-4: it holds the load purged under generation 3.
        assertEquals(1, hold.restore(4));
        assertFalse(Files.exists(before));
        assertEquals("2", read(after));
        hold.purgedOnReplay(before);
        hold.purgedOnReplay(after);
        assertFalse(Files.exists(after), "the replayed load purged it again");
        hold.replayEnded();
        // The hold still keeps it until a checkpoint does.
        assertEquals(1, hold.restore(4));
        hold.replayEnded();
        hold.release(5);
        Files.delete(after);
        assertEquals(0, hold.restore(0));
    }

    @Test
    public void theReplayReadsTheHeldFileInPlaceOfOneStagedSince() throws IOException {
        final PurgedFileHold hold = new PurgedFileHold(dir.resolve("hold"));
        final Path file = staged("rows.csv", "old");
        hold.hold(file);
        staged("rows.csv", "new");
        assertEquals(1, hold.restore(0));
        assertEquals("old", read(file), "the replayed load reads what it loaded");
        hold.purgedOnReplay(file);
        assertTrue(Files.exists(file));
        assertEquals("new", read(file), "the file staged since is back once the load purged the held one");
    }

    @Test
    public void aFileStagedSinceComesBackWhenTheReplayDoesNotPurge() throws IOException {
        final PurgedFileHold hold = new PurgedFileHold(dir.resolve("hold"));
        final Path file = staged("rows.csv", "old");
        hold.hold(file);
        staged("rows.csv", "new");
        assertEquals(1, hold.restore(0));
        hold.replayEnded();
        assertEquals("new", read(file));
    }

    @Test
    public void aRecoveryThatDidNotEndPutsTheFileStagedSinceBackFirst() throws IOException {
        final PurgedFileHold hold = new PurgedFileHold(dir.resolve("hold"));
        final Path file = staged("rows.csv", "old");
        hold.hold(file);
        staged("rows.csv", "new");
        assertEquals(1, hold.restore(0));
        // The process dies during the replay: a new recovery starts from the files as they lie.
        final PurgedFileHold again = new PurgedFileHold(dir.resolve("hold"));
        assertEquals(1, again.restore(0));
        assertEquals("old", read(file));
        again.purgedOnReplay(file);
        assertEquals("new", read(file));
    }

    @Test
    public void aFileThatCannotBeHeldLeavesNothingOfItsEntryBehind() throws IOException {
        final Path root = dir.resolve("hold");
        final IOException full = new IOException("the disk is full");
        final PurgedFileHold hold = new PurgedFileHold(root) {
            @Override
            void writeOrigin(final Path origin, final Path place) throws IOException {
                // As a disk that fills up leaves it: the file made, and nothing written into it.
                Files.createFile(origin);
                throw full;
            }
        };
        final Path file = staged("rows.csv", "kept");
        hold.setGeneration(2);
        final IOException raised = assertThrows(IOException.class, new Executable() {
            @Override
            public void execute() throws IOException {
                hold.hold(file);
            }
        });
        assertSame(full, raised);
        assertEquals("kept", read(file), "the file stays on its stage");
        final List<String> left = new ArrayList<String>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(root.resolve("2"))) {
            for (final Path entry : entries) {
                left.add(entry.getFileName().toString());
            }
        }
        assertEquals(Collections.<String>emptyList(), left, "the hold keeps no half of an entry");
        assertEquals(0, hold.restore(0));
        assertEquals("kept", read(file));
    }
}
