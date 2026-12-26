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

import dev.frostlake.metastore.EnforcedKey;
import dev.frostlake.metastore.HybridForeignKey;
import dev.frostlake.metastore.HybridForeignKeys;
import dev.frostlake.metastore.HybridKeys;
import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The keys a hybrid table holds as a statement writes it (documented: its PRIMARY KEY, UNIQUE and FOREIGN KEY
 * constraints are enforced row by row, and a foreign key takes RESTRICT and NO ACTION alone, for an UPDATE and a
 * DELETE alike). An INSERT's row names a parent row with each of its foreign keys; an UPDATE leaves the table holding
 * no primary or UNIQUE key twice and its rows naming parent rows; and neither an UPDATE nor a DELETE takes away a key
 * value that a row of a hybrid child table still names. Each refusal is the one the key's index answers (see
 * HybridKeys), raised before the statement writes any row; what other sessions commit after it is judged by the
 * COMMIT (see {@code ForeignKeyCommitCheck}).
 */
final class HybridKeyGuard {

    private final QueryExecutor executor;

    /**
     * The key values of the parents the rows of one INSERT name, by parent and columns (see parentKeysOf): filled
     * only through {@link #refuseOrphanRowOfStatement}, which a guard made for that statement alone is asked.
     */
    private final Map<List<String>, Set<List<Object>>> parentKeys = new HashMap<>();

    /**
     * @param executor the executor whose catalog and storage hold the tables
     */
    HybridKeyGuard(final QueryExecutor executor) {
        this.executor = executor;
    }

    /** Read when asked: a guard is made while its executor is. */
    private HybridForeignKeys foreignKeys() {
        return new HybridForeignKeys(executor.getCatalog());
    }

    /**
     * A hybrid table's foreign keys hold row by row (documented): a row whose key no row of the parent holds, a NULL
     * key included, is refused, the parent rows this transaction has written counted. A row of a table whose key
     * names the table itself is its own parent when it holds the key it names, so a self-referencing table takes its
     * first row.
     */
    void refuseOrphanRow(final Table table, final String fullyQualifiedName, final Row row) {
        if (!table.isHybrid()) {
            return;
        }
        for (final ForeignKeyConstraint key : foreignKeys().of(table, fullyQualifiedName)) {
            final List<Object> values = namedBy(table, key, row);
            if (values == null || !namesItself(table, fullyQualifiedName, key, values, row)
                    && !parentHolds(key, values)) {
                throw new RuntimeException(HybridKeys.foreignKeyViolated(table, key));
            }
        }
    }

    /**
     * The same judgement for the rows one statement writes into a table, one after another: the key values of a
     * parent other than the table itself are read once for the statement, which changes none of them, where
     * {@link #refuseOrphanRow} reads the parent's rows for every row. A table that is its own parent is read row by
     * row, since each row written may be the next one's parent.
     */
    void refuseOrphanRowOfStatement(final Table table, final String fullyQualifiedName, final Row row) {
        if (!table.isHybrid()) {
            return;
        }
        for (final ForeignKeyConstraint key : foreignKeys().of(table, fullyQualifiedName)) {
            final List<Object> values = namedBy(table, key, row);
            final boolean held;
            if (values == null) {
                held = false;
            } else if (HybridForeignKeys.parentOf(key).equals(fullyQualifiedName)) {
                held = namesItself(table, fullyQualifiedName, key, values, row) || parentHolds(key, values);
            } else {
                // A value the set does not hold is looked up among the rows, which compare as values do.
                held = parentKeysOf(key).contains(HybridKeys.keyOf(table, key.getColumnNames(), row))
                    || parentHolds(key, values);
            }
            if (!held) {
                throw new RuntimeException(HybridKeys.foreignKeyViolated(table, key));
            }
        }
    }

    /** A row's values under a foreign key's columns, or null when one of them is NULL. */
    private static List<Object> namedBy(final Table table, final ForeignKeyConstraint key, final Row row) {
        final List<Object> values = new ArrayList<>();
        for (final String column : key.getColumnNames()) {
            final int index = table.getColumnIndex(column);
            final Object value = index >= 0 && index < row.getValues().size() ? row.getValue(index) : null;
            if (value == null) {
                return null;
            }
            values.add(value);
        }
        return values;
    }

    /** The values a key's parent holds under the columns the key names, read once for this guard's statement. */
    private Set<List<Object>> parentKeysOf(final ForeignKeyConstraint key) {
        final List<String> cached = new ArrayList<>(key.getReferencedColumns());
        cached.add(HybridForeignKeys.parentOf(key));
        Set<List<Object>> held = parentKeys.get(cached);
        if (held == null) {
            final Table parent = executor.getCatalog().resolveTable(key.getReferencedTable());
            held = heldKeys(parent, key.getReferencedColumns(), storedRows(key.getReferencedTable()));
            parentKeys.put(cached, held);
        }
        return held;
    }

    /** The values rows hold under a key's columns, a row with a NULL among them left out. */
    private static Set<List<Object>> heldKeys(final Table table, final List<String> columns, final List<Row> rows) {
        final Set<List<Object>> held = new HashSet<>();
        for (final Row row : rows) {
            final List<Object> value = HybridKeys.keyOf(table, columns, row);
            if (value != null) {
                held.add(value);
            }
        }
        return held;
    }

    /** Whether a row's foreign key names the table it is written to, and the row holds the key it names. */
    private boolean namesItself(final Table table, final String name, final ForeignKeyConstraint key,
                                final List<Object> values, final Row row) {
        if (!HybridForeignKeys.parentOf(key).equals(name)) {
            return false;
        }
        final List<Object> named = HybridKeys.keyOf(table, key.getReferencedColumns(), row);
        final List<Object> held = new ArrayList<>();
        for (final Object value : values) {
            held.add(ValueComparisons.canonicalGroupKeyValue(value));
        }
        return named != null && named.equals(held);
    }

    /**
     * Whether a hybrid table of the parent's database other than the parent itself holds a foreign key that names it:
     * such a parent cannot be truncated as long as the relationship exists (documented).
     *
     * @param parent     the table
     * @param parentName its full name
     * @return whether another table references it
     */
    boolean isReferenced(final Table parent, final String parentName) {
        if (!parent.isHybrid()) {
            return false;
        }
        for (final HybridForeignKey reference : foreignKeys().on(parentName)) {
            if (!reference.childName().equals(parentName)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a row of the key's parent holds these values in its referenced columns. */
    private boolean parentHolds(final ForeignKeyConstraint key, final List<Object> values) {
        final String parentName = key.getReferencedTable();
        final Table parent = executor.getCatalog().resolveTable(parentName);
        final List<Integer> slots = new ArrayList<>();
        for (final String column : key.getReferencedColumns()) {
            slots.add(parent.getColumnIndex(column));
        }
        for (final Row candidate : storedRows(parentName)) {
            boolean match = true;
            for (int i = 0; i < slots.size() && match; i++) {
                final int slot = slots.get(i);
                final Object held = slot >= 0 && slot < candidate.getValues().size() ? candidate.getValue(slot) : null;
                match = held != null && ValueComparisons.compareValues(held, values.get(i)) == 0;
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    /**
     * Refuse an UPDATE that would break one of a table's keys, before any row is written: no row it changes takes a
     * primary or UNIQUE key value another row holds once it is done, where the table holds its rows to the key (see
     * EnforcedKey); and on a hybrid table every row it writes names a parent row with each foreign key, and no row it
     * changes takes away a key value a child row still names.
     *
     * @param table   the table
     * @param name    its full name
     * @param rows    every row the table holds as the statement sees it
     * @param changed the rows the UPDATE changes, among {@code rows} by identity
     * @param images  their new images, in the same order
     */
    void requireUpdate(final Table table, final String name, final List<Row> rows, final List<Row> changed,
                       final List<Row> images) {
        if (changed.isEmpty()) {
            return;
        }
        for (final EnforcedKey key : enforcedKeys(table)) {
            requireDistinct(key, rows, changed, images);
        }
        if (!table.isHybrid()) {
            return;
        }
        final Map<Row, Row> imageOf = new IdentityHashMap<>();
        for (int i = 0; i < changed.size(); i++) {
            imageOf.put(changed.get(i), images.get(i));
        }
        final List<Row> after = new ArrayList<>(rows.size());
        for (final Row row : rows) {
            final Row image = imageOf.get(row);
            after.add(image != null ? image : row);
        }
        // A key on the table itself names the rows as the statement leaves them: rows renumbered together go on
        // naming each other.
        final List<ForeignKeyConstraint> keys = foreignKeys().of(table, name);
        for (final ForeignKeyConstraint key : keys) {
            final boolean ownParent = HybridForeignKeys.parentOf(key).equals(name);
            // Another parent's keys are read once for the rows this call judges.
            final Set<List<Object>> left = ownParent ? heldKeys(table, key.getReferencedColumns(), after)
                : heldKeys(executor.getCatalog().resolveTable(key.getReferencedTable()), key.getReferencedColumns(),
                    storedRows(key.getReferencedTable()));
            for (final Row image : images) {
                final List<Object> values = namedBy(table, key, image);
                // A value another parent's set does not hold is looked up among its rows, which compare as values do.
                final boolean held = values != null
                    && (left.contains(HybridKeys.keyOf(table, key.getColumnNames(), image))
                        || !ownParent && parentHolds(key, values));
                if (!held) {
                    throw new RuntimeException(HybridKeys.foreignKeyViolated(table, key));
                }
            }
        }
        refuseReferencedRows(table, name, changed, after);
    }

    private static void requireDistinct(final EnforcedKey key, final List<Row> rows, final List<Row> changed,
                                        final List<Row> images) {
        final Set<List<Object>> taken = key.requireDistinct(changed, images);
        if (taken.isEmpty()) {
            return;
        }
        final Set<Row> written = Collections.newSetFromMap(new IdentityHashMap<Row, Boolean>());
        written.addAll(changed);
        for (final Row row : rows) {
            if (!written.contains(row)) {
                key.requireNotTaken(taken, row);
            }
        }
    }

    /**
     * Refuse a row an INSERT writes at once that takes a primary or UNIQUE key of a row another open transaction
     * deleted or changed: the table no longer holds that row, and it is committed still and comes back when the
     * transaction rolls back. An UPDATE or a MERGE of the table waits for that transaction's lock instead.
     *
     * @param table the table
     * @param name  its full name
     * @param row   the row about to be stored
     */
    void refuseKeyOfOpenWrite(final Table table, final String name, final Row row) {
        final List<EnforcedKey> keys = enforcedKeys(table);
        if (keys.isEmpty()) {
            return;
        }
        for (final Row standing : executor.getTransactionManager().rowsOpenWritesTook(name)) {
            for (final EnforcedKey key : keys) {
                final List<Object> value = key.valueOf(row);
                if (value != null && value.equals(key.valueOf(standing))) {
                    throw key.repeatedBy(row);
                }
            }
        }
    }

    /**
     * Refuse a DELETE of a hybrid table's rows while a child row still names a key value only they hold, before any
     * row is deleted.
     *
     * @param table   the table
     * @param name    its full name
     * @param rows    every row the table holds as the statement sees it
     * @param deleted the rows the DELETE takes away, among {@code rows} by identity
     */
    void requireDelete(final Table table, final String name, final List<Row> rows, final List<Row> deleted) {
        if (!table.isHybrid() || deleted.isEmpty()) {
            return;
        }
        final Set<Row> leaving = Collections.newSetFromMap(new IdentityHashMap<Row, Boolean>());
        leaving.addAll(deleted);
        final List<Row> kept = new ArrayList<>();
        for (final Row row : rows) {
            if (!leaving.contains(row)) {
                kept.add(row);
            }
        }
        refuseReferencedRows(table, name, deleted, kept);
    }

    /**
     * The rows an INSERT OVERWRITE is about to replace, for {@link #requireOverwritten} once it has written its own.
     *
     * @param table the table
     * @param name  its full name
     * @return its rows as the statement sees them
     */
    List<Row> rowsToOverwrite(final Table table, final String name) {
        return table.isHybrid() ? storedRows(name) : Collections.<Row>emptyList();
    }

    /**
     * Refuse an INSERT OVERWRITE that left out a key value a child row names, as the DELETE of the rows it replaced is
     * refused.
     *
     * @param table    the table
     * @param name     its full name
     * @param replaced what {@link #rowsToOverwrite} answered
     */
    void requireOverwritten(final Table table, final String name, final List<Row> replaced) {
        if (!replaced.isEmpty()) {
            refuseReferencedRows(table, name, replaced, storedRows(name));
        }
    }

    /**
     * Whether an UPDATE of a table is judged by its keys: every hybrid table's, and an ordinary one's where the engine
     * enforces keys.
     */
    boolean holdsKeys(final Table table) {
        return !enforcedKeys(table).isEmpty();
    }

    private List<EnforcedKey> enforcedKeys(final Table table) {
        return EnforcedKey.of(table, executor.getStorageEngine().isEnforcePrimaryKey(),
            executor.getStorageEngine().isEnforceUniqueKey());
    }

    /**
     * Refuse rows leaving a hybrid parent while a row of a hybrid table of its database names, by a foreign key, a key
     * value they held that no row the parent keeps holds: refused as that child's key, which takes RESTRICT and NO
     * ACTION alone.
     *
     * @param parent     the parent
     * @param parentName its full name
     * @param leaving    the rows as they were before the statement
     * @param kept       every row the parent holds after it
     */
    private void refuseReferencedRows(final Table parent, final String parentName, final List<Row> leaving,
                                      final List<Row> kept) {
        for (final HybridForeignKey reference : foreignKeys().on(parentName)) {
            refuseNamedRows(reference.child(), reference.childName(), reference.key(), parent, leaving, kept,
                reference.childName().equals(parentName) ? kept : null);
        }
    }

    /**
     * Refuse the leaving rows' key values that a child row names and no kept row holds.
     *
     * @param remaining the child's rows after the statement where it is its own parent, or null for its rows as they
     *                  stand
     */
    private void refuseNamedRows(final Table child, final String childName, final ForeignKeyConstraint key,
                                 final Table parent, final List<Row> leaving, final List<Row> kept,
                                 final List<Row> remaining) {
        final Set<List<Object>> held = new HashSet<>();
        for (final Row row : kept) {
            final List<Object> value = HybridKeys.keyOf(parent, key.getReferencedColumns(), row);
            if (value != null) {
                held.add(value);
            }
        }
        final Set<List<Object>> gone = new HashSet<>();
        for (final Row row : leaving) {
            final List<Object> value = HybridKeys.keyOf(parent, key.getReferencedColumns(), row);
            if (value != null && !held.contains(value)) {
                gone.add(value);
            }
        }
        if (gone.isEmpty()) {
            return;
        }
        for (final Row row : remaining != null ? remaining : storedRows(childName)) {
            final List<Object> value = HybridKeys.keyOf(child, key.getColumnNames(), row);
            if (value != null && gone.contains(value)) {
                throw new RuntimeException(HybridKeys.foreignKeyViolated(child, key));
            }
        }
    }

    /**
     * A table's rows as this transaction sees them: what it has inserted, updated and deleted but not committed is
     * counted, a pending update's new image in place of the row and a pending delete's row gone.
     */
    private List<Row> storedRows(final String name) {
        final String storage = executor.getFullyQualifiedTableName(name);
        final TableStorage rows = executor.getStorageEngine().getTableStorage(storage);
        if (executor.isDeferredApply()) {
            return executor.getTransactionManager().getCurrentTransaction().getWriteSet().overlayRows(storage, rows);
        }
        // Where DML applies at once the table holds what other open transactions wrote, which is not committed.
        return executor.getTransactionManager().rowsWithoutOpenWrites(storage);
    }
}
