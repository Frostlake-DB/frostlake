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

import dev.frostlake.config.EngineConfig;
import dev.frostlake.types.NumericType;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** The data directories released versions wrote, as {@link ReleasedDirectoryWriter} had them do. */
final class ReleasedDirectories {

    private ReleasedDirectories() {
    }

    /** Lays one out in a new directory. */
    static Path unpack(final String name, final Path to) throws IOException {
        Files.createDirectories(to.resolve("stages"));
        try (InputStream in = ReleasedDirectories.class.getResourceAsStream("/released/" + name + ".zip");
                ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                final Path file = to.resolve(entry.getName());
                Files.createDirectories(file.getParent());
                Files.copy(zip, file);
            }
        }
        return to;
    }

    /** An engine's settings for a directory: one with a log as a server is given it, or one kept by snapshots. */
    static EngineConfig config(final Path directory, final boolean log) {
        final EngineConfig config = new EngineConfig();
        if (log) {
            config.setProperty(EngineConfig.PROP_DATA_DIRECTORY, directory.toString());
            config.setProperty(EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL, "0");
        } else {
            config.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
            config.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, directory.toString());
            config.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        }
        return config;
    }

    /** Gives every saved {@link NumericType} of a directory another serial number, and tells how many files had one. */
    static int renumber(final Path directory, final long number) throws IOException {
        final byte[] name = NumericType.class.getName().getBytes(StandardCharsets.UTF_8);
        final int[] changed = {0};
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attributes) throws IOException {
                final byte[] bytes = Files.readAllBytes(file);
                boolean found = false;
                for (int at = 0; at + name.length + Long.BYTES <= bytes.length; at++) {
                    // A class is described by its name, the length before it, and its number after it.
                    if (Arrays.equals(name, 0, name.length, bytes, at, at + name.length)) {
                        ByteBuffer.wrap(bytes).putLong(at + name.length, number);
                        found = true;
                    }
                }
                if (found) {
                    Files.write(file, bytes);
                    changed[0]++;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return changed[0];
    }
}
