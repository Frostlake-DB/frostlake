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

import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The rows of a table a statement writes as the session sees them: a masking policy applies wherever its column is
 * referenced (documented), so the WHERE of an UPDATE or a DELETE, the ON and the AND of a MERGE and the values either
 * writes read the policy's answers, while the row written back keeps every stored value the statement does not set.
 * A table without a masked column is seen as it is stored.
 */
final class TargetSight {

    private final QueryExecutor executor;
    private final Table table;
    private final boolean masked;
    private final Map<Row, Row> seen = new IdentityHashMap<>();

    /**
     * @param executor the engine's executor
     * @param table    the table written
     */
    TargetSight(final QueryExecutor executor, final Table table) {
        this.executor = executor;
        this.table = table;
        this.masked = executor.masksAny(table);
    }

    /** Whether the session sees other values than the stored ones. */
    boolean isMasked() {
        return masked;
    }

    /**
     * A stored row as the session sees it.
     *
     * @param stored the row
     * @return the row seen, {@code stored} itself where no column is masked
     */
    Row of(final Row stored) {
        if (!masked) {
            return stored;
        }
        final Row known = seen.get(stored);
        return known != null ? known : ofAll(Collections.singletonList(stored)).get(0);
    }

    /**
     * Stored rows as the session sees them, each masked once however often it is asked for.
     *
     * @param stored the rows
     * @return the rows seen, in the same order
     */
    List<Row> ofAll(final List<Row> stored) {
        if (!masked) {
            return stored;
        }
        final List<Row> unseen = new ArrayList<>();
        for (final Row row : stored) {
            if (!seen.containsKey(row)) {
                seen.put(row, null);
                unseen.add(row);
            }
        }
        final List<Row> shown = executor.maskedForReader(unseen, table);
        for (int i = 0; i < unseen.size(); i++) {
            seen.put(unseen.get(i), shown.get(i));
        }
        final List<Row> answered = new ArrayList<>(stored.size());
        for (final Row row : stored) {
            answered.add(seen.get(row));
        }
        return answered;
    }

    /**
     * The stored rows whose seen ones a filter kept.
     *
     * @param stored the rows the filter was given, as stored
     * @param kept   the seen rows it kept, in their order
     * @return the stored rows, in the same order
     */
    List<Row> storedOf(final List<Row> stored, final List<Row> kept) {
        if (!masked) {
            return kept;
        }
        final Map<Row, Row> back = new IdentityHashMap<>();
        for (final Row row : stored) {
            back.put(seen.get(row), row);
        }
        final List<Row> rows = new ArrayList<>(kept.size());
        for (final Row row : kept) {
            rows.add(back.get(row));
        }
        return rows;
    }
}
