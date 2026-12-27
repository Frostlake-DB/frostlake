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
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The files an engine that keeps a write-ahead log holds the applied refreshes of its secondary databases in: each
 * the copy a refresh gave a database and the identities it gave what the copy brought, written before the log's
 * record names it, so that a restart applies the refresh again from this engine's own disk and asks no other account
 * for anything. A table whose rows the database held before the refresh is written as the name of the table that
 * held them: the restart reaches the record with the database as it stood then, from the refreshes before it or from
 * the checkpoint. A file is written under a name
 * no record names, and takes the name its record gives it once it is whole; a checkpoint's snapshot holds what every
 * refresh before it applied, and the files go.
 */
public final class ReplicaRefreshFiles {

    private static final String UNFINISHED = ".tmp";
    private static final String APPLIED = ".copy";

    private final Path directory;

    /**
     * @param directory where the files lie, beside the log
     */
    public ReplicaRefreshFiles(final Path directory) {
        this.directory = directory;
    }

    /**
     * Writes a copy, and the identities its refresh gives what it brings, to a file no record names yet and forces
     * it to disk.
     *
     * @param copy       the copy
     * @param identities the identities the secondary's tables and tags take, by the primary's
     * @param places     the tables of the secondary database that hold rows of the copy as the refresh is applied,
     *                   by the rows' write mark, whose rows are not written; null to write all rows
     * @return the file, for {@link #publish}
     * @throws IOException when it cannot be written
     */
    public Path write(final DatabaseCopy copy, final Map<String, String> identities,
                      final Map<Long, TablePlace> places) throws IOException {
        Files.createDirectories(directory);
        final Path file = directory.resolve("refresh-" + UUID.randomUUID() + UNFINISHED);
        try (FileOutputStream out = new FileOutputStream(file.toFile())) {
            final DataOutputStream head = new DataOutputStream(out);
            head.writeInt(identities.size());
            for (final Map.Entry<String, String> identity : identities.entrySet()) {
                head.writeUTF(identity.getKey());
                head.writeUTF(identity.getValue());
            }
            head.flush();
            copy.writeLogged(out, places);
            out.flush();
            out.getFD().sync();
        }
        return file;
    }

    /**
     * Gives a written file the name a log record is about to name, durably.
     *
     * @param written the file {@link #write} made
     * @return the name, for the record
     * @throws IOException when the file cannot be renamed
     */
    public String publish(final Path written) throws IOException {
        final String name = written.getFileName().toString();
        final String ref = name.substring(0, name.length() - UNFINISHED.length()) + APPLIED;
        Files.move(written, directory.resolve(ref), StandardCopyOption.ATOMIC_MOVE);
        DurableFiles.syncDirectory(directory);
        return ref;
    }

    /**
     * Reads what a record names.
     *
     * @param ref     the record's file name
     * @param inPlace the rows the secondary database holds where the record stands in the log
     * @return the copy and the identities its refresh gave
     * @throws IOException when the file is missing or unreadable
     */
    public AppliedRefresh read(final String ref, final RowsInPlace inPlace) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(directory.resolve(ref)))) {
            final DataInputStream head = new DataInputStream(in);
            final int count = head.readInt();
            final Map<String, String> identities = new LinkedHashMap<String, String>();
            for (int i = 0; i < count; i++) {
                final String key = head.readUTF();
                identities.put(key, head.readUTF());
            }
            return new AppliedRefresh(DatabaseCopy.readLogged(in, inPlace), identities);
        }
    }

    /** Lets a file go that was written and never named: its refresh failed before the log held it. */
    public void discard(final Path written) {
        try {
            Files.deleteIfExists(written);
        } catch (final IOException left) {
            // Left for the next start to clear.
            return;
        }
    }

    /** Lets every applied refresh's file go: a checkpoint's snapshot holds what they applied. */
    public void dropApplied() {
        drop(APPLIED);
    }

    /** Lets go what a former run wrote and never named. */
    public void dropUnfinished() {
        drop(UNFINISHED);
    }

    private void drop(final String suffix) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "refresh-*" + suffix)) {
            for (final Path file : files) {
                Files.deleteIfExists(file);
            }
        } catch (final IOException left) {
            // What could not be removed is removed by the next checkpoint or start.
            return;
        }
    }
}
