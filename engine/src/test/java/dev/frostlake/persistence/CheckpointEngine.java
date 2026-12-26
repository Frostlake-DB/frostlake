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
import dev.frostlake.storage.Row;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** An engine that keeps its data in a directory, and what the tests of its checkpoints ask of the files there. */
final class CheckpointEngine {

    private final Path dir;
    private final List<DatabaseEngine> started = new ArrayList<DatabaseEngine>();
    private long seen;

    CheckpointEngine(final Path dir) {
        this.dir = dir;
    }

    /** Starts an engine on the directory; one started before is left as a process that ended would leave it. */
    DatabaseEngine start(final String... settings) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        for (int i = 0; i < settings.length; i += 2) {
            config.setProperty(settings[i], settings[i + 1]);
        }
        try {
            // With stages of its own a copied directory is not taken for a former version's, which copies the shared ones.
            Files.createDirectories(dir.resolve("stages"));
        } catch (final IOException notMade) {
            throw new UncheckedIOException(notMade);
        }
        final DatabaseEngine engine = new DatabaseEngine(config);
        started.add(engine);
        return engine;
    }

    void stopAll() {
        for (final DatabaseEngine engine : started) {
            engine.shutdown();
        }
    }

    Path checkpoints() {
        return dir.resolve("wal-checkpoints");
    }

    Path rows() {
        return checkpoints().resolve("rows");
    }

    /** The names in a directory, in order, each followed by its size where sizes are asked for. */
    static List<String> names(final Path directory) throws IOException {
        final List<String> names = new ArrayList<String>();
        if (Files.isDirectory(directory)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
                for (final Path file : files) {
                    names.add(file.getFileName().toString());
                }
            }
        }
        names.sort(null);
        return names;
    }

    /** The bytes the files of rows take. */
    long rowBytes() throws IOException {
        long bytes = 0L;
        for (final String name : names(rows())) {
            bytes += Files.size(rows().resolve(name));
        }
        return bytes;
    }

    /** Writes a checkpoint and tells how many rows it wrote. */
    int checkpoint(final DatabaseEngine engine) throws IOException {
        engine.checkpoint();
        final TreeMap<Long, Path> files = new TreeMap<Long, Path>();
        for (final String name : names(rows())) {
            files.put(Long.valueOf(name.substring(2, name.length() - 4)), rows().resolve(name));
        }
        int rows = 0;
        for (final Path file : files.tailMap(Long.valueOf(seen), false).values()) {
            rows += rowsIn(file);
        }
        if (!files.isEmpty()) {
            seen = Math.max(seen, files.lastKey().longValue());
        }
        return rows;
    }

    /** The rows a file holds, counted frame by frame. */
    static int rowsIn(final Path file) throws IOException {
        final ByteBuffer bytes = ByteBuffer.wrap(Files.readAllBytes(file));
        bytes.position(2 * Integer.BYTES);
        final int writer = bytes.getShort();
        bytes.position(bytes.position() + writer + Long.BYTES);
        int rows = 0;
        while (bytes.hasRemaining()) {
            bytes.getLong();
            rows += bytes.getInt();
            final int length = bytes.getInt();
            bytes.position(bytes.position() + Integer.BYTES + length);
        }
        return rows;
    }

    /** A query's rows on one line: rows as "a, b | c, d", or the refusal. */
    static String answer(final DatabaseEngine engine, final String sql) {
        final StringBuilder rows = new StringBuilder();
        try {
            for (final Row row : engine.executeQuery(sql).getRows()) {
                rows.append(rows.length() > 0 ? " | " : "");
                for (int i = 0; i < row.size(); i++) {
                    rows.append(i > 0 ? ", " : "").append(row.getValue(i));
                }
            }
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
        return rows.toString();
    }
}
