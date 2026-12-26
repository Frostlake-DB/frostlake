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

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/** Copies of an engine's directory, as a crash at that moment leaves it, and what a directory holds. */
final class DirectoryCopies {

    private DirectoryCopies() {
    }

    /**
     * Copies a directory whole, without the lock file.
     *
     * @param from the directory
     * @param to   the copy, which is made
     * @return the copy
     */
    static Path copy(final Path from, final Path to) throws IOException {
        Files.createDirectories(to);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(from)) {
            for (final Path entry : entries) {
                final Path target = to.resolve(entry.getFileName().toString());
                if (Files.isDirectory(entry)) {
                    copy(entry, target);
                } else if (!DataDirectoryLock.LOCK_FILE_NAME.equals(entry.getFileName().toString())) {
                    Files.copy(entry, target, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
        return to;
    }

    /**
     * Every file of a directory, by its path in it, with a hash of its bytes; the lock file is left out.
     *
     * @param directory the directory
     * @return the files
     */
    static Map<String, String> contents(final Path directory) throws IOException {
        final Map<String, String> files = new TreeMap<String, String>();
        add(directory, "", files);
        return files;
    }

    private static void add(final Path directory, final String prefix, final Map<String, String> files)
            throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (final Path entry : entries) {
                final String name = prefix + entry.getFileName();
                if (Files.isDirectory(entry)) {
                    files.put(name + "/", "");
                    add(entry, name + "/", files);
                } else if (!DataDirectoryLock.LOCK_FILE_NAME.equals(name)) {
                    final byte[] bytes = Files.readAllBytes(entry);
                    files.put(name, bytes.length + ":" + Arrays.hashCode(bytes));
                }
            }
        }
    }
}
