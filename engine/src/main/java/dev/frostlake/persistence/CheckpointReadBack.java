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

import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.storage.WrittenChunk;
import dev.frostlake.storage.WrittenRows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * Reads a checkpoint back from the disk and compares each row with the engine's, value by value: a row changed in place
 * since a checkpoint wrote it, or one found at another's place, differs. Of use to the engine's own tests.
 */
final class CheckpointReadBack {

    private CheckpointReadBack() {
    }

    /**
     * Compares.
     *
     * @param directory where the checkpoints lie
     * @param ref       the checkpoint's name
     * @param draft     what was written
     * @throws IOException when the checkpoint cannot be read
     */
    static void compare(final Path directory, final String ref, final CheckpointDraft draft) throws IOException {
        final CheckpointState state;
        try {
            state = CheckpointState.read(directory.resolve(ref));
        } catch (final ClassNotFoundException unknown) {
            throw new IOException(unknown);
        }
        final LoadedRows read = LoadedRows.read(draft.number, directory.resolve(CheckpointFiles.ROWS), state.frames);
        for (final Map.Entry<TableStorage, WrittenRows> table : draft.written.entrySet()) {
            for (final Map.Entry<Object[], WrittenChunk> chunk : table.getValue().chunks().entrySet()) {
                compare(table.getKey(), table.getValue(), chunk.getKey(), chunk.getValue().places(), read);
            }
        }
    }

    private static void compare(final TableStorage table, final WrittenRows rows, final Object[] held,
                                final long[] places, final LoadedRows read) throws IOException {
        if (held.length != places.length) {
            throw new AssertionError("Table " + table.tableName() + " has a chunk of " + held.length + " rows and "
                + places.length + " places");
        }
        for (int i = 0; i < held.length; i++) {
            final Row row = (Row) held[i];
            final Row back = read.row(places[i]);
            if (read.id(places[i]) != rows.idOf(held, i) || !same(row, back)) {
                throw new AssertionError("Table " + table.tableName() + " holds " + row + " as row "
                    + rows.idOf(held, i) + " and the checkpoint " + back + " as row " + read.id(places[i]));
            }
        }
    }

    private static boolean same(final Row row, final Row back) throws IOException {
        boolean same = row.size() == back.size();
        for (int i = 0; same && i < row.size(); i++) {
            final Object value = row.getValue(i);
            final Object read = back.getValue(i);
            same = value == null || read == null ? value == read : value.getClass() == read.getClass()
                && (value.equals(read) || Arrays.equals(bytes(value), bytes(read)));
        }
        return same;
    }

    private static byte[] bytes(final Object value) throws IOException {
        final ByteArrayOutputStream held = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(held)) {
            out.writeObject(value);
        }
        return held.toByteArray();
    }
}
