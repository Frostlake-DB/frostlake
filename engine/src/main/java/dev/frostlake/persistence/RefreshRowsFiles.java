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

import java.io.BufferedInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.UUID;

/**
 * The files an engine that keeps a write-ahead log holds the rows of its larger dynamic-table refreshes in, beside the
 * log: a refresh that changed few rows has them in its record, one that changed many has them in a file the record
 * names, which is written before the engine is held for the refresh's publication. A file is written under a name no
 * record names, and takes the name its record gives it once it is whole; a checkpoint's snapshot holds what every
 * refresh logged before it left, and the files go.
 */
public final class RefreshRowsFiles {

    private static final String UNFINISHED = ".tmp";
    private static final String LOGGED = ".rows";

    private final Path directory;

    /**
     * @param directory where the files lie, beside the log
     */
    public RefreshRowsFiles(final Path directory) {
        this.directory = directory;
    }

    /**
     * Names a file no record names yet, for the caller to write; its directory is made.
     *
     * @return the file
     * @throws IOException when the directory cannot be made
     */
    public Path begin() throws IOException {
        Files.createDirectories(directory);
        return directory.resolve("rows-" + UUID.randomUUID() + UNFINISHED);
    }

    /**
     * Forces a file written whole to disk, and closes it.
     *
     * @param out the file's stream
     * @throws IOException when the disk refuses
     */
    public static void finish(final FileOutputStream out) throws IOException {
        final boolean interrupted = InterruptHold.take();
        try {
            out.getFD().sync();
        } finally {
            InterruptHold.giveBack(interrupted);
            out.close();
        }
    }

    /**
     * Gives a written file the name a log record is about to name, durably.
     *
     * @param written the file {@link #begin} named, written whole
     * @return the name, for the record
     * @throws IOException when the file cannot be renamed
     */
    public String publish(final Path written) throws IOException {
        final String ref = nameOf(written);
        Files.move(written, directory.resolve(ref), StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.syncDirectory(directory);
        return ref;
    }

    /**
     * The name {@link #publish} gives a file.
     *
     * @param written the file {@link #begin} named
     * @return the name a record is to hold
     */
    public static String nameOf(final Path written) {
        final String name = written.getFileName().toString();
        return name.substring(0, name.length() - UNFINISHED.length()) + LOGGED;
    }

    /**
     * Gives a file written whole the name a statement about to be logged knows it by, durably.
     *
     * @param ref the name, as {@link #nameOf} answered it
     * @return the file's size
     * @throws IOException when the file cannot be renamed
     */
    public long publishNamed(final String ref) throws IOException {
        final Path written = unpublished(ref);
        final long size = Files.size(written);
        publish(written);
        return size;
    }

    /**
     * Lets a file go that no record names, by the name it was to have; one that has that name stays.
     *
     * @param ref the name, as {@link #nameOf} answered it
     */
    public void discardNamed(final String ref) {
        discard(unpublished(ref));
    }

    private Path unpublished(final String ref) {
        return directory.resolve(ref.substring(0, ref.length() - LOGGED.length()) + UNFINISHED);
    }

    /**
     * Opens what a record names.
     *
     * @param ref the record's file name
     * @return the rows
     * @throws IOException when the file is missing or unreadable
     */
    public InputStream open(final String ref) throws IOException {
        return new BufferedInputStream(Files.newInputStream(directory.resolve(ref)));
    }

    /** Lets a file go that no record names: its refresh was not published. */
    public void discard(final Path written) {
        try {
            Files.deleteIfExists(written);
        } catch (final IOException left) {
            // Left for the next start to clear.
            return;
        }
    }

    /** Lets every logged refresh's file go: a checkpoint's snapshot holds what they left. */
    public void dropLogged() {
        drop(LOGGED, null);
    }

    /**
     * Lets go what a former run left that no record of the log names: a file it had not finished, or had named and
     * not logged, and one a checkpoint was about to let go.
     *
     * @param named the files the log's records name
     */
    public void keepOnly(final Set<String> named) {
        drop(UNFINISHED, null);
        drop(LOGGED, named);
    }

    private void drop(final String suffix, final Set<String> kept) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "rows-*" + suffix)) {
            for (final Path file : files) {
                if (kept == null || !kept.contains(file.getFileName().toString())) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (final IOException left) {
            // What could not be removed is removed by the next checkpoint or start.
            return;
        }
    }
}
