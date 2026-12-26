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

import dev.frostlake.metastore.LoadRecord;
import dev.frostlake.storage.Row;

import java.util.Collection;
import java.util.List;

/** What a COPY into a table read of its stage. */
public final class CopyLoad {

    private final boolean stored;
    private final List<Row> rows;
    private final Collection<String> files;
    private final List<LoadRecord> history;
    private final List<Row> answered;

    /**
     * @param stored   whether the load came to storing rows, none included; false where its stage holds no files at all
     * @param rows     the rows it stores
     * @param files    the keys of the files that count as loaded by it
     * @param history  the records of the files it read
     * @param answered the rows the statement answers, one for each file
     */
    public CopyLoad(final boolean stored, final List<Row> rows, final Collection<String> files,
                    final List<LoadRecord> history, final List<Row> answered) {
        this.stored = stored;
        this.rows = rows;
        this.files = files;
        this.history = history;
        this.answered = answered;
    }

    /** Whether the load came to storing rows. */
    public boolean isStored() {
        return stored;
    }

    /** The rows it stores. */
    public List<Row> getRows() {
        return rows;
    }

    /** The keys of the files that count as loaded by it. */
    public Collection<String> getFiles() {
        return files;
    }

    /** The records of the files it read. */
    public List<LoadRecord> getHistory() {
        return history;
    }

    /** The rows the statement answers. */
    public List<Row> getAnswered() {
        return answered;
    }
}
