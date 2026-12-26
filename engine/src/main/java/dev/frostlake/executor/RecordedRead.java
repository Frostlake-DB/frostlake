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

import dev.frostlake.persistence.SavedObjectStream;
import dev.frostlake.storage.Row;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.util.ArrayList;
import java.util.List;

/** What a replayed statement first read, as {@link ReadRecorder} wrote it. */
final class RecordedRead {

    private final ObjectInputStream in;
    private final List<?> head;

    RecordedRead(final InputStream stream) throws IOException {
        boolean opened = false;
        try {
            in = new SavedObjectStream(stream);
            head = (List<?>) in.readUnshared();
            opened = true;
        } catch (final ClassNotFoundException | ClassCastException unknown) {
            throw new IOException(unknown.getMessage(), unknown);
        } finally {
            if (!opened) {
                stream.close();
            }
        }
    }

    /** What went before the rows. */
    List<?> head() {
        return head;
    }

    /** Every row, in order; the read is closed. */
    List<Row> rows() {
        final List<Row> rows = new ArrayList<Row>();
        try (ObjectInputStream values = in) {
            List<?> batch = (List<?>) values.readUnshared();
            while (batch != null) {
                for (final Object row : batch) {
                    rows.add(new Row(new ArrayList<Object>((List<?>) row)));
                }
                batch = (List<?>) values.readUnshared();
            }
        } catch (final IOException | ClassNotFoundException | ClassCastException unread) {
            throw unreadable(unread);
        }
        return rows;
    }

    /** The failure of a replay whose recorded read cannot be read. */
    static RuntimeException unreadable(final Exception cause) {
        return new RuntimeException("what the statement read does not read back from beside the log: "
            + cause.getMessage(), cause);
    }
}
