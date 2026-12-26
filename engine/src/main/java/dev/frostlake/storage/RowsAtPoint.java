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

package dev.frostlake.storage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A table's rows as they stood at an AT or BEFORE point, which the relation reading them is planned by: what the rows
 * the table holds now say of a column is said of other rows. The rows are read when a fact or the scan first asks for
 * them, and each fact is read from them once.
 */
public abstract class RowsAtPoint {

    private List<Row> rows;
    private final Map<String, Object> facts = new HashMap<>();

    /**
     * Reads the version's rows from the table's history.
     *
     * @return the rows
     */
    protected abstract List<Row> read();

    /**
     * The version's rows.
     *
     * @return the rows, which the reader leaves as they are
     */
    public final synchronized List<Row> rows() {
        if (rows == null) {
            rows = read();
        }
        return rows;
    }

    /**
     * What the version's rows say for a plan.
     *
     * @param asked  what is asked, the same text for the same question (see {@link TableStorage#columnFact})
     * @param reader reads the fact from the rows
     * @param <T>    the fact
     * @return the fact, which may be null
     */
    @SuppressWarnings("unchecked")
    public final synchronized <T> T fact(final String asked, final ColumnFactReader<T> reader) {
        if (!facts.containsKey(asked)) {
            TableStorage.noteFactDrawn();
            facts.put(asked, reader.read(rows()));
        }
        return (T) facts.get(asked);
    }
}
