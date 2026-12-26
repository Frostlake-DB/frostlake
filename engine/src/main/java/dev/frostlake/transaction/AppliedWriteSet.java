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

package dev.frostlake.transaction;

import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamCapture;
import dev.frostlake.storage.AppliedRows;
import dev.frostlake.storage.TableStorage;

import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The changes a COMMIT has written into the tables and the streams that capture them, until the COMMIT is complete:
 * its tables stay marked as part-way until {@link #end}, so no reader keeps what it reads of them meanwhile (see
 * {@link TableStorage#beginApply}), and what goes wrong before then takes every change back.
 */
final class AppliedWriteSet {

    private final Collection<TableStorage> tables;
    private final List<AppliedRows> written = new ArrayList<>();
    private final Map<Stream, StreamCapture> captured = new IdentityHashMap<>();

    /**
     * Marks every table about to be written, before the first one is.
     *
     * @param tables the tables
     */
    AppliedWriteSet(final Collection<TableStorage> tables) {
        this.tables = tables;
        for (final TableStorage table : tables) {
            table.beginApply();
        }
    }

    /** Begins to write a table. */
    AppliedRows begin(final TableStorage table) {
        final AppliedRows rows = new AppliedRows(table);
        written.add(rows);
        return rows;
    }

    /** Begins to capture changes in streams: each is noted as it stood before the first table that feeds it. */
    void capturing(final List<Stream> streams) {
        for (final Stream stream : streams) {
            if (!captured.containsKey(stream)) {
                captured.put(stream, stream.beginCapture());
            }
        }
    }

    /** Takes every change back, the last table first. */
    void undo() {
        for (final StreamCapture capture : captured.values()) {
            capture.undo();
        }
        for (int i = written.size() - 1; i >= 0; i--) {
            written.get(i).undo();
        }
    }

    /** The COMMIT is over, whichever way: the tables may be read. */
    void end() {
        for (final TableStorage table : tables) {
            table.endApply();
        }
    }
}
