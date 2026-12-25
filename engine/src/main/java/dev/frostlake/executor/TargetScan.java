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
import dev.frostlake.storage.TableStorage;
import dev.frostlake.transaction.TransactionWriteSet;

import java.util.ArrayList;
import java.util.List;

/**
 * The committed rows of a table a statement writes, as the statement's transaction sees them - its pending updates
 * applied, the rows it deleted left out - each with its identity. Where the transaction has changed nothing in the
 * table yet they are the table's rows as a scan reads them, and know the statistics of the chunks they stand in.
 */
final class TargetScan {

    private final List<Row> rows;
    private final List<Long> ids;

    private TargetScan(final List<Row> rows, final List<Long> ids) {
        this.rows = rows;
        this.ids = ids;
    }

    /**
     * @param executor the engine's executor
     * @param table    the table written
     * @param name     its storage name
     * @param writeSet what the transaction has written, or null where a statement's writes apply at once
     * @return the rows
     */
    static TargetScan of(final QueryExecutor executor, final Table table, final String name,
                         final TransactionWriteSet writeSet) {
        final TableStorage storage = executor.getStorageEngine().getTableStorage(name);
        if (writeSet == null || writeSet.leavesUntouched(name)) {
            final List<Long> ids = new ArrayList<>();
            final List<Row> rows = storage.scanBoundedWithIds(
                executor.clusteringColumns(table.getClusterKeys(), table.getColumns()), ids);
            return new TargetScan(rows, ids);
        }
        final int count = storage.getRowCount();
        final List<Row> rows = new ArrayList<>(count);
        final List<Long> ids = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final long id = storage.getRowId(i);
            if (writeSet.isDeleted(name, id)) {
                continue;
            }
            final Row pending = writeSet.pendingUpdate(name, id);
            rows.add(pending != null ? pending : storage.getRow(i));
            ids.add(Long.valueOf(id));
        }
        return new TargetScan(rows, ids);
    }

    /** The rows, in the table's order. */
    List<Row> rows() {
        return rows;
    }

    /** The rows' identities, position by position. */
    List<Long> ids() {
        return ids;
    }

    /**
     * The rows and, after them, the ones the transaction inserted.
     *
     * @param pending the rows inserted and not committed yet
     * @return the rows themselves where there are none
     */
    List<Row> with(final List<Row> pending) {
        if (pending.isEmpty()) {
            return rows;
        }
        final List<Row> all = new ArrayList<>(rows);
        all.addAll(pending);
        return all;
    }
}
