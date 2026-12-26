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
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The names of a write-ahead log's checkpoints on the disk: {@code cp-<n>/state} for a checkpoint, and
 * {@code rows/r-<n>.dat} for the rows, which several checkpoints name; a checkpoint of a former version is
 * {@code cp-<n>/catalog.dat} with every table's rows under {@code cp-<n>/tables}. What is deleted here is deleted by
 * these names alone, and through no link: a file of any other name stays where it is.
 */
public final class CheckpointFiles {

    private static final Logger logger = LoggerFactory.getLogger(CheckpointFiles.class);

    /** The directory of the rows, beside the checkpoints'. */
    static final String ROWS = "rows";
    /** A checkpoint's state, written last: a checkpoint without it was never whole. */
    static final String STATE = "state";
    /** What a former version's checkpoint has in its place. */
    static final String FORMER_STATE = "catalog.dat";

    private static final Pattern CHECKPOINT = Pattern.compile("cp-[0-9]+");
    private static final Pattern ROW_FILE = Pattern.compile("r-[0-9]{1,18}\\.dat");
    private static final Pattern TABLE_FILE = Pattern.compile(".*\\.dat");
    private static final Pattern STATE_FILE = Pattern.compile("(state|catalog\\.dat)(\\.tmp)?");
    private static final Pattern TABLES = Pattern.compile("tables");
    private static final Pattern SHADOWED = Pattern.compile("shadowed");

    private CheckpointFiles() {
    }

    /** The name of a file of rows. */
    static String rowFile(final long number) {
        return "r-" + number + ".dat";
    }

    /**
     * Whether a directory holds a whole checkpoint, of this version's form or a former one's.
     *
     * @param checkpoint the checkpoint's directory
     * @return whether its state is there
     */
    public static boolean isWhole(final Path checkpoint) {
        return Files.isRegularFile(checkpoint.resolve(STATE)) || isFormer(checkpoint);
    }

    /** Whether a directory holds a former version's checkpoint. */
    static boolean isFormer(final Path checkpoint) {
        return Files.isRegularFile(checkpoint.resolve(FORMER_STATE));
    }

    /** The highest number a file of rows has, or 0. */
    static long highestRowFile(final Path checkpoints) throws IOException {
        long highest = 0L;
        final Path rows = checkpoints.resolve(ROWS);
        if (Files.isDirectory(rows)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(rows)) {
                for (final Path file : files) {
                    if (ROW_FILE.matcher(file.getFileName().toString()).matches()) {
                        highest = Math.max(highest, numberOf(file));
                    }
                }
            }
        }
        return highest;
    }

    private static long numberOf(final Path rowFile) {
        final String name = rowFile.getFileName().toString();
        return Long.parseLong(name.substring("r-".length(), name.length() - ".dat".length()));
    }

    /** Deletes the files of rows but those of the numbers given. */
    static void deleteRowFilesBut(final Path checkpoints, final Set<Long> kept) {
        final Path rows = checkpoints.resolve(ROWS);
        if (!isOwnDirectory(rows)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(rows)) {
            for (final Path file : files) {
                if (ROW_FILE.matcher(file.getFileName().toString()).matches()
                        && !kept.contains(Long.valueOf(numberOf(file)))) {
                    deleteFile(file);
                }
            }
        } catch (final IOException unread) {
            logger.warn("Could not clean up the rows no checkpoint names in {}", rows, unread);
        }
    }

    /**
     * Deletes a checkpoint: its state, and the tables of a former version's.
     *
     * @param checkpoint the checkpoint's directory
     */
    public static void deleteCheckpoint(final Path checkpoint) {
        if (!CHECKPOINT.matcher(checkpoint.getFileName().toString()).matches() || !isOwnDirectory(checkpoint)) {
            return;
        }
        // The state first: what is left after a crash on the way is a checkpoint that was never whole.
        deleteFilesIn(checkpoint, STATE_FILE);
        final Path tables = checkpoint.resolve(TABLES.pattern());
        if (isOwnDirectory(tables)) {
            final Path shadowed = tables.resolve(SHADOWED.pattern());
            if (isOwnDirectory(shadowed)) {
                deleteFilesIn(shadowed, TABLE_FILE);
                deleteDirectory(shadowed);
            }
            deleteFilesIn(tables, TABLE_FILE);
            deleteDirectory(tables);
        }
        deleteDirectory(checkpoint);
    }

    private static boolean isOwnDirectory(final Path path) {
        return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static void deleteFilesIn(final Path directory, final Pattern names) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (final Path file : files) {
                if (names.matcher(file.getFileName().toString()).matches()) {
                    deleteFile(file);
                }
            }
        } catch (final IOException unread) {
            logger.warn("Could not clean up {}", directory, unread);
        }
    }

    /** Deletes a file, and nothing that is not one. */
    static void deleteFile(final Path file) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.delete(file);
        } catch (final IOException undeleted) {
            logger.warn("Could not delete {}", file, undeleted);
        }
    }

    private static void deleteDirectory(final Path directory) {
        try {
            Files.delete(directory);
        } catch (final DirectoryNotEmptyException holdsMore) {
            logger.info("{} is kept: it holds files the engine did not write", directory);
        } catch (final IOException undeleted) {
            logger.warn("Could not delete {}", directory, undeleted);
        }
    }
}
