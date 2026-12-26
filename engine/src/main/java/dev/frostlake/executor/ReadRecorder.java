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

package dev.frostlake.executor;

import dev.frostlake.persistence.RefreshRowsFiles;
import dev.frostlake.storage.Row;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Writes what a statement read, for its record: a head, and rows in batches (see {@link RecordedRead}). */
final class ReadRecorder {

    private static final int BATCH = 1024;

    private final RefreshRowsOutput out;

    ReadRecorder(final RefreshRowsFiles files) {
        this.out = new RefreshRowsOutput(files);
    }

    /**
     * Writes a read whole, and forces it to disk where it lies in a file.
     *
     * @param head what goes before the rows, of values the platform serializes
     * @param rows the rows
     * @throws IOException when it cannot be written, or a value of it cannot; nothing is left of it then
     */
    void write(final ArrayList<Object> head, final List<Row> rows) throws IOException {
        boolean whole = false;
        try {
            final ObjectOutputStream values = new ObjectOutputStream(out);
            values.writeUnshared(head);
            values.reset();
            ArrayList<ArrayList<Object>> batch = new ArrayList<ArrayList<Object>>();
            for (final Row row : rows) {
                batch.add(new ArrayList<Object>(row.getValues()));
                if (batch.size() == BATCH) {
                    values.writeUnshared(batch);
                    // Without this the stream remembers every value written.
                    values.reset();
                    batch = new ArrayList<ArrayList<Object>>();
                }
            }
            if (!batch.isEmpty()) {
                values.writeUnshared(batch);
            }
            values.writeObject(null);
            values.flush();
            out.finish();
            whole = true;
        } finally {
            if (!whole) {
                out.discard();
            }
        }
    }

    /** The bytes a record is to hold, or null where they are in {@link #file}. */
    byte[] inRecord() {
        return out.inRecord();
    }

    /** The file that holds the read, or null where a record is to hold it. */
    Path file() {
        return out.file();
    }

    /** The name a record gives the file. */
    String ref() {
        return RefreshRowsFiles.nameOf(out.file());
    }

    /** Lets the file go: no record will name it. */
    void discard() {
        out.discard();
    }
}
