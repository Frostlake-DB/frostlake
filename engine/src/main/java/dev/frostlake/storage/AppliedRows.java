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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What a COMMIT writes into one table's rows, noted as it is written so that it can be taken back whole: the rows it
 * replaced and the ones it deleted, where each stood. It notes no more than what changes, whatever the table holds.
 * The rows are updated first, then deleted at one stroke, then appended.
 */
public final class AppliedRows {

    private final TableStorage table;
    private final int rowsBefore;
    private final Instant changedBefore;
    private final long changesBefore;
    private final List<Integer> replacedAt = new ArrayList<>();
    private final List<Row> replaced = new ArrayList<>();
    /** The positions of the deleted rows, the lowest first, with the rows and their identities. */
    private final List<Integer> deletedAt = new ArrayList<>();
    private final List<Row> deleted = new ArrayList<>();
    private final List<Long> deletedIds = new ArrayList<>();

    /**
     * @param table the table about to be written
     */
    public AppliedRows(final TableStorage table) {
        this.table = table;
        this.rowsBefore = table.getRowCount();
        this.changedBefore = table.metadata().getLastDataChange();
        this.changesBefore = table.metadata().getDataChangeCount();
    }

    /**
     * Replaces a row.
     *
     * @param index the row's position
     * @param row   its new image
     */
    public void update(final int index, final Row row) {
        final Row before = table.getRow(index);
        replacedAt.add(Integer.valueOf(index));
        replaced.add(before);
        table.update(index, row);
    }

    /**
     * Deletes rows.
     *
     * @param indices their positions
     */
    public void deleteAll(final List<Integer> indices) {
        final List<Integer> ascending = new ArrayList<>(indices);
        Collections.sort(ascending);
        final List<Row> rows = new ArrayList<>(ascending.size());
        final List<Long> ids = new ArrayList<>(ascending.size());
        for (final Integer index : ascending) {
            rows.add(table.getRow(index.intValue()));
            ids.add(Long.valueOf(table.getRowId(index.intValue())));
        }
        table.deleteAll(indices);
        deletedAt.addAll(ascending);
        deleted.addAll(rows);
        deletedIds.addAll(ids);
    }

    /**
     * Adds a row whose keys the commit has judged (see {@link TableStorage#requireApplicable}).
     *
     * @param row the row
     */
    public void append(final Row row) {
        table.append(row);
    }

    /** Takes everything back: the table holds the rows it held, each where it stood and under its identity. */
    public void undo() {
        table.takeBack(this);
        table.metadata().restoreDataChange(changedBefore, changesBefore);
    }

    int rowsBefore() {
        return rowsBefore;
    }

    List<Integer> replacedAt() {
        return replacedAt;
    }

    List<Row> replaced() {
        return replaced;
    }

    List<Integer> deletedAt() {
        return deletedAt;
    }

    List<Row> deleted() {
        return deleted;
    }

    List<Long> deletedIds() {
        return deletedIds;
    }
}
