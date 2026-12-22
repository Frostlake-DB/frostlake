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

import dev.frostlake.executor.ValueComparisons;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.HybridForeignKey;
import dev.frostlake.metastore.HybridForeignKeys;
import dev.frostlake.metastore.HybridKeys;
import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The foreign keys of hybrid tables, judged once more as a COMMIT begins. Each statement judged them against what its
 * transaction saw then; another session may have committed since, a parent row deleted that a new child row names, or
 * a child row written that names a parent row deleted here. Judged is the state the COMMIT would leave: the committed
 * rows under the transaction's own changes.
 *
 * <p>Read is only what can have come apart: the parents of the rows the transaction inserted or gave another parent,
 * through the parent's primary key where the foreign key names it, and the children of a table that loses a key value.
 * A transaction that wrote no hybrid table reads nothing.
 */
final class ForeignKeyCommitCheck {

    private final TransactionWriteSet writeSet;
    private final StorageEngine storage;
    private final HybridForeignKeys foreignKeys;

    ForeignKeyCommitCheck(final TransactionWriteSet writeSet, final Catalog catalog, final StorageEngine storage) {
        this.writeSet = writeSet;
        this.storage = storage;
        this.foreignKeys = new HybridForeignKeys(catalog);
    }

    /**
     * The tables whose rows {@link #requireHeld} may read, told from the catalog without reading a row.
     *
     * @return their storage
     */
    Set<RowsLocked> tablesRead() {
        final Set<RowsLocked> read = Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());
        for (final String name : hybridTablesWritten()) {
            if (writeSet.writesRows(name)) {
                for (final ForeignKeyConstraint key : foreignKeys.of(tableOf(name), name)) {
                    addStorage(HybridForeignKeys.parentOf(key), read);
                }
            }
            if (writeSet.replacesRows(name)) {
                for (final HybridForeignKey reference : foreignKeys.on(name)) {
                    addStorage(reference.childName(), read);
                }
            }
        }
        return read;
    }

    private void addStorage(final String name, final Set<RowsLocked> read) {
        if (storage.hasTable(name)) {
            read.add(storage.getTableStorage(name));
        }
    }

    /** Refuses the COMMIT where it would leave a child row whose key no parent row holds. */
    void requireHeld() {
        for (final String name : hybridTablesWritten()) {
            final Table table = tableOf(name);
            final List<ForeignKeyConstraint> keys = writeSet.writesRows(name) ? foreignKeys.of(table, name)
                : Collections.<ForeignKeyConstraint>emptyList();
            final List<HybridForeignKey> references = writeSet.replacesRows(name) ? foreignKeys.on(name)
                : Collections.<HybridForeignKey>emptyList();
            if (keys.isEmpty() && references.isEmpty()) {
                continue;
            }
            final List<Row> before = new ArrayList<>();
            final List<Row> after = new ArrayList<>();
            writeSet.changedRows(name, storage.getTableStorage(name), before, after);
            for (final ForeignKeyConstraint key : keys) {
                requireParents(table, key, before, after);
            }
            for (final HybridForeignKey reference : references) {
                requireNotNamed(reference, table, name, before, after);
            }
        }
    }

    /** Each written row that takes a value of a foreign key finds a parent row that holds it. */
    private void requireParents(final Table child, final ForeignKeyConstraint key, final List<Row> before,
                                final List<Row> after) {
        final Map<List<Object>, List<Object>> taken = new LinkedHashMap<>();
        for (int i = 0; i < after.size(); i++) {
            final List<Object> value = keyOf(child, key.getColumnNames(), after.get(i));
            if (value != null && !value.equals(keyOf(child, key.getColumnNames(), before.get(i)))) {
                taken.put(value, valuesOf(child, key.getColumnNames(), after.get(i)));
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
            gone.add(keyOf(parent, referenced, row));
        }
        gone.remove(null);
        for (final Row row : after) {
            gone.remove(keyOf(parent, referenced, row));
        }
        if (gone.isEmpty() || !storage.hasTable(reference.childName())) {
            return;
        }
        final Map<List<Object>, List<Object>> named = new LinkedHashMap<>();
        for (final Row row : writeSet.overlayRows(reference.childName(),
                storage.getTableStorage(reference.childName()))) {
            final List<Object> value = keyOf(reference.child(), reference.key().getColumnNames(), row);
            if (value != null && gone.contains(value)) {
                named.put(value, valuesOf(reference.child(), reference.key().getColumnNames(), row));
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
        final TableStorage stored = storage.getTableStorage(parentName);
        final Table parent = stored.metadata();
        final Set<List<Object>> missing = new LinkedHashSet<>(values.keySet());
        if (parent.getPrimaryKeys().equals(referenced)) {
            for (final Row row : writeSet.writtenRows(parentName)) {
                missing.remove(keyOf(parent, referenced, row));
            }
            for (final List<Object> value : new ArrayList<>(missing)) {
                final long holder = stored.rowIdOfPrimaryKey(value);
                if (holder >= 0 && !writeSet.isDeleted(parentName, holder)
                        && writeSet.pendingUpdate(parentName, holder) == null) {
                    missing.remove(value);
                }
            }
            if (missing.isEmpty()) {
                return true;
            }
        }
        final List<Row> rows = writeSet.overlayRows(parentName, stored);
        for (final Row row : rows) {
            missing.remove(keyOf(parent, referenced, row));
        }
        // Columns of two types may hold equal values that are not carried alike: compared as the statement did.
        for (final List<Object> value : missing) {
            if (!anyEquals(rows, parent, referenced, values.get(value))) {
                return false;
            }
        }
        return true;
    }

    private static boolean anyEquals(final List<Row> rows, final Table parent, final List<String> referenced,
                                     final List<Object> value) {
        for (final Row row : rows) {
            final List<Object> held = valuesOf(parent, referenced, row);
            boolean equal = true;
            for (int i = 0; equal && i < value.size(); i++) {
                equal = held.get(i) != null && ValueComparisons.compareValues(held.get(i), value.get(i)) == 0;
            }
            if (equal) {
                return true;
            }
        }
        return false;
    }

    private static List<Object> keyOf(final Table table, final List<String> columns, final Row row) {
        return row == null ? null : HybridKeys.keyOf(table, columns, row);
    }

    /** A row's values under a key's columns as the row holds them. */
    private static List<Object> valuesOf(final Table table, final List<String> columns, final Row row) {
        final List<Object> values = new ArrayList<>();
        for (final String column : columns) {
            final int slot = table.getColumnIndex(column);
            values.add(slot >= 0 && slot < row.size() ? row.getValue(slot) : null);
        }
        return values;
    }

    private List<String> hybridTablesWritten() {
        final List<String> written = new ArrayList<>();
        for (final String name : writeSet.changedTables()) {
            if (storage.hasTable(name) && tableOf(name).isHybrid()) {
                written.add(name);
            }
        }
        return written;
    }

    private Table tableOf(final String name) {
        return storage.getTableStorage(name).metadata();
    }
}
