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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.HybridForeignKey;
import dev.frostlake.metastore.HybridForeignKeys;
import dev.frostlake.metastore.HybridKeys;
import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.StorageEngine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The foreign keys of hybrid tables, judged as a COMMIT begins where DML applies at once: what
 * {@link ForeignKeyCommitCheck} judges where it is buffered. The transaction's changes stand in the tables already, so
 * they are read from its log - each row as it was before the transaction and as the transaction leaves it - and the
 * state judged is the tables as they stand without what other open transactions wrote, which is not committed and may
 * never be (see {@link TransactionManager#rowsWithoutOpenWrites}).
 */
final class LoggedForeignKeyCommitCheck {

    private final List<TransactionLog> logs;
    private final StorageEngine storage;
    private final TransactionManager transactions;
    private final HybridForeignKeys foreignKeys;

    /**
     * @param logs         the operations the committing transaction logged, in order
     * @param catalog      the catalog that holds the tables
     * @param storage      the tables' rows
     * @param transactions the engine's transactions, which tell what the other open ones wrote
     */
    LoggedForeignKeyCommitCheck(final List<TransactionLog> logs, final Catalog catalog, final StorageEngine storage,
                                final TransactionManager transactions) {
        this.logs = logs;
        this.storage = storage;
        this.transactions = transactions;
        this.foreignKeys = new HybridForeignKeys(catalog);
    }

    /** Refuses the COMMIT where it would leave a child row whose key no parent row holds. */
    void requireHeld() {
        final Map<String, Map<Long, Row>> before = new LinkedHashMap<>();
        final Map<String, Map<Long, Row>> after = new LinkedHashMap<>();
        readChanges(before, after);
        for (final Map.Entry<String, Map<Long, Row>> changed : before.entrySet()) {
            final String name = changed.getKey();
            final Table table = storage.getTableStorage(name).metadata();
            final List<Row> was = new ArrayList<>(changed.getValue().values());
            final List<Row> is = new ArrayList<>(after.get(name).values());
            for (final ForeignKeyConstraint key : foreignKeys.of(table, name)) {
                requireParents(table, key, was, is);
            }
            for (final HybridForeignKey reference : foreignKeys.on(name)) {
                requireNotNamed(reference, table, name, was, is);
            }
        }
    }

    /**
     * Reads, for each hybrid table the transaction wrote, every row it changed: as it was before the transaction, null
     * for a row it added, and as the transaction leaves it, null for a row it deleted. Both maps hold the same rows
     * in the same order.
     */
    private void readChanges(final Map<String, Map<Long, Row>> before, final Map<String, Map<Long, Row>> after) {
        for (final TransactionLog log : logs) {
            final String name = log.getTableName();
            if (!storage.hasTable(name) || !storage.getTableStorage(name).metadata().isHybrid()) {
                continue;
            }
            Map<Long, Row> was = before.get(name);
            if (was == null) {
                was = new LinkedHashMap<>();
                before.put(name, was);
                after.put(name, new LinkedHashMap<Long, Row>());
            }
            final Map<Long, Row> is = after.get(name);
            if (log instanceof InsertLog) {
                final Long id = Long.valueOf(((InsertLog) log).getRowId());
                if (!was.containsKey(id)) {
                    was.put(id, null);
                }
                is.put(id, ((InsertLog) log).getRow());
            } else if (log instanceof UpdateLog) {
                final Long id = Long.valueOf(((UpdateLog) log).getRowId());
                if (!was.containsKey(id)) {
                    was.put(id, ((UpdateLog) log).getOldRow());
                }
                is.put(id, ((UpdateLog) log).getNewRow());
            } else if (log instanceof DeleteLog) {
                final Long id = Long.valueOf(((DeleteLog) log).getRowId());
                if (!was.containsKey(id)) {
                    was.put(id, ((DeleteLog) log).getRow());
                }
                is.put(id, null);
            }
        }
    }

    /** Each written row that takes a value of a foreign key finds a parent row that holds it. */
    private void requireParents(final Table child, final ForeignKeyConstraint key, final List<Row> before,
                                final List<Row> after) {
        final Map<List<Object>, List<Object>> taken = new LinkedHashMap<>();
        for (int i = 0; i < after.size(); i++) {
            final List<Object> value = ForeignKeyCommitCheck.keyOf(child, key.getColumnNames(), after.get(i));
            if (value != null
                    && !value.equals(ForeignKeyCommitCheck.keyOf(child, key.getColumnNames(), before.get(i)))) {
                taken.put(value, ForeignKeyCommitCheck.valuesOf(child, key.getColumnNames(), after.get(i)));
            }
        }
        if (!areHeld(taken, HybridForeignKeys.parentOf(key), key.getReferencedColumns())) {
            throw new RuntimeException(HybridKeys.foreignKeyViolated(child, key));
        }
    }

    /** No child row names a key value the written rows took from their table. */
    private void requireNotNamed(final HybridForeignKey reference, final Table parent, final String parentName,
                                 final List<Row> before, final List<Row> after) {
        final List<String> referenced = reference.key().getReferencedColumns();
        final Set<List<Object>> gone = new HashSet<>();
        for (final Row row : before) {
            gone.add(ForeignKeyCommitCheck.keyOf(parent, referenced, row));
        }
        gone.remove(null);
        for (final Row row : after) {
            gone.remove(ForeignKeyCommitCheck.keyOf(parent, referenced, row));
        }
        if (gone.isEmpty() || !storage.hasTable(reference.childName())) {
            return;
        }
        final Map<List<Object>, List<Object>> named = new LinkedHashMap<>();
        for (final Row row : transactions.rowsWithoutOpenWrites(reference.childName())) {
            final List<Object> value =
                ForeignKeyCommitCheck.keyOf(reference.child(), reference.key().getColumnNames(), row);
            if (value != null && gone.contains(value)) {
                named.put(value,
                    ForeignKeyCommitCheck.valuesOf(reference.child(), reference.key().getColumnNames(), row));
            }
        }
        if (!areHeld(named, parentName, referenced)) {
            throw new RuntimeException(HybridKeys.foreignKeyViolated(reference.child(), reference.key()));
        }
    }

    /**
     * Whether rows of a parent hold each of these key values once the transaction is committed. A parent that is gone
     * took the foreign keys that named it along, and holds nothing back.
     *
     * @param values each value in the form values are told apart in, with the value as the child row holds it
     */
    private boolean areHeld(final Map<List<Object>, List<Object>> values, final String parentName,
                            final List<String> referenced) {
        if (values.isEmpty() || !storage.hasTable(parentName)) {
            return true;
        }
        final Table parent = storage.getTableStorage(parentName).metadata();
        final List<Row> rows = transactions.rowsWithoutOpenWrites(parentName);
        final Set<List<Object>> missing = new LinkedHashSet<>(values.keySet());
        for (final Row row : rows) {
            missing.remove(ForeignKeyCommitCheck.keyOf(parent, referenced, row));
        }
        // Columns of two types may hold equal values that are not carried alike: compared as the statement did.
        for (final List<Object> value : missing) {
            if (!ForeignKeyCommitCheck.anyEquals(rows, parent, referenced, values.get(value))) {
                return false;
            }
        }
        return true;
    }
}
