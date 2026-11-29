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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The saves of a data directory, each whole in a directory of its own. A save is written into a new generation -
 * {@code gen-000007/catalog.dat} and {@code gen-000007/tables/} - and the directory's {@code CURRENT} file is
 * switched to name it only once every file of it is on the disk, by a rename that either happened or did not. A
 * save a crash interrupts therefore leaves the save before it as it was, catalog and rows together, and what it
 * wrote is cleared away by the next one; the generation a switch leaves behind is deleted after the switch.
 *
 * <p>A directory written before there were generations holds {@code catalog.dat} and {@code tables/} themselves:
 * it is read as it is, and its first save moves it to a generation.
 */
final class SnapshotGenerations {

    private static final Logger logger = LoggerFactory.getLogger(SnapshotGenerations.class);
    private static final String CURRENT = "CURRENT";
    private static final String PREFIX = "gen-";

    private final Path dataDirectory;

    SnapshotGenerations(final Path dataDirectory) {
        this.dataDirectory = dataDirectory;
    }

    /** The catalog file of a save's directory. */
    static Path catalogOf(final Path save) {
        return save.resolve("catalog.dat");
    }

    /** The table files' directory of a save's directory. */
    static Path tablesOf(final Path save) {
        return save.resolve("tables");
    }

    /**
     * The directory holding the save to load: the generation {@code CURRENT} names, or the data directory itself
     * where it was written before there were generations or holds no save yet.
     *
     * @return the directory
     * @throws IOException where {@code CURRENT} names a generation that is not there
     */
    Path current() throws IOException {
        final Path pointer = dataDirectory.resolve(CURRENT);
        if (!Files.isRegularFile(pointer)) {
            return dataDirectory;
        }
        final String named = new String(Files.readAllBytes(pointer), StandardCharsets.UTF_8).trim();
        final Path generation = dataDirectory.resolve(named);
        if (numberOf(named) < 0 || !Files.isDirectory(generation)) {
            throw new IOException("The data directory's " + CURRENT + " file names the save '" + named
                + "', which is not in " + dataDirectory);
        }
        return generation;
    }

    /**
     * Begins a save: what an interrupted save left is cleared away, and a new generation's directory is made.
     *
     * @return the directory to write the save into
     * @throws IOException where the directory cannot be made
     */
    Path begin() throws IOException {
        final Path kept = Files.isRegularFile(dataDirectory.resolve(CURRENT)) ? current() : null;
        long last = 0;
        for (final Path generation : generations()) {
            last = Math.max(last, numberOf(generation.getFileName().toString()));
            if (!generation.equals(kept)) {
                deleteTree(generation);
            }
        }
        final Path next = dataDirectory.resolve(String.format(Locale.ROOT, "%s%06d", PREFIX, last + 1));
        Files.createDirectories(tablesOf(next));
        return next;
    }

    /**
     * Ends a save whose every file is on the disk: {@code CURRENT} is switched to it, and the save before it is
     * deleted.
     *
     * @param generation the directory {@link #begin} gave
     * @throws IOException where the switch cannot be made; the save before it then stays the current one
     */
    void commit(final Path generation) throws IOException {
        DurableFiles.syncDirectory(generation);
        DurableFiles.syncDirectory(dataDirectory);
        final Path pointer = dataDirectory.resolve(CURRENT);
        final Path written = dataDirectory.resolve(CURRENT + ".tmp");
        Files.write(written, generation.getFileName().toString().getBytes(StandardCharsets.UTF_8));
        DurableFiles.syncFile(written);
        Files.move(written, pointer, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.syncDirectory(dataDirectory);
        // Nothing reads what the switch left behind: a failure to delete it loses no save.
        try {
            for (final Path other : generations()) {
                if (!other.equals(generation)) {
                    deleteTree(other);
                }
            }
            Files.deleteIfExists(catalogOf(dataDirectory));
            deleteTree(tablesOf(dataDirectory));
        } catch (final IOException left) {
            logger.warn("Could not delete the save before {}: {}", generation.getFileName(), left.getMessage());
        }
    }

    /** Deletes every save of the directory. */
    void clear() throws IOException {
        Files.deleteIfExists(dataDirectory.resolve(CURRENT));
        Files.deleteIfExists(dataDirectory.resolve(CURRENT + ".tmp"));
        for (final Path generation : generations()) {
            deleteTree(generation);
        }
        Files.deleteIfExists(catalogOf(dataDirectory));
        deleteTree(tablesOf(dataDirectory));
    }

    private List<Path> generations() throws IOException {
        final List<Path> found = new ArrayList<>();
        if (!Files.isDirectory(dataDirectory)) {
            return found;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dataDirectory)) {
            for (final Path entry : entries) {
                if (numberOf(entry.getFileName().toString()) >= 0 && Files.isDirectory(entry)) {
                    found.add(entry);
                }
            }
        }
        return found;
    }

    /** The number of a generation's name, or -1 for a name that is no generation's. */
    private static long numberOf(final String name) {
        if (!name.startsWith(PREFIX) || name.length() == PREFIX.length()) {
            return -1;
        }
        long number = 0;
        for (int i = PREFIX.length(); i < name.length(); i++) {
            final char digit = name.charAt(i);
            if (digit < '0' || digit > '9' || name.length() - PREFIX.length() > 18) {
                return -1;
            }
            number = number * 10 + (digit - '0');
        }
        return number;
    }

    private static void deleteTree(final Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes)
                    throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(final Path dir, final IOException failed) throws IOException {
                if (failed != null) {
                    throw failed;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
