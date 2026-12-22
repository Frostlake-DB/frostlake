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

package dev.frostlake.metastore;

import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.UniqueConstraint;
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A key whose values a table's rows may not repeat: its PRIMARY KEY or one of its UNIQUE keys, held whole however many
 * columns it spans. A hybrid table holds every key it declares (documented); an ordinary one holds its keys only where
 * the engine is configured to ({@code constraints.enforce.primaryKey}, {@code constraints.enforce.uniqueKey}). A row
 * with a NULL in the key repeats none.
 */
public final class EnforcedKey {

    private final Table table;
    private final List<String> columns;
    private final boolean primary;

    private EnforcedKey(final Table table, final List<String> columns, final boolean primary) {
        this.table = table;
        this.columns = columns;
        this.primary = primary;
    }

    /**
     * The keys a table holds its rows to, the primary key first. A UNIQUE key over all of the primary key's columns
     * is left out, since no two rows can repeat it without repeating the primary key; one over part of them is not.
     *
     * @param table          the table
     * @param enforcePrimary whether an ordinary table holds its primary key
     * @param enforceUnique  whether an ordinary table holds its UNIQUE keys
     * @return the keys, none for most tables
     */
    public static List<EnforcedKey> of(final Table table, final boolean enforcePrimary, final boolean enforceUnique) {
        final boolean holdsPrimary = enforcePrimary || table.isHybrid();
        final boolean holdsUnique = enforceUnique || table.isHybrid();
        if (!holdsPrimary && !holdsUnique) {
            return Collections.emptyList();
        }
        final List<EnforcedKey> keys = new ArrayList<>();
        final List<String> primaryColumns = table.getPrimaryKeys();
        final boolean primaryHeld = holdsPrimary && !primaryColumns.isEmpty();
        if (primaryHeld) {
            keys.add(new EnforcedKey(table, primaryColumns, true));
        }
        if (holdsUnique) {
            for (final UniqueConstraint unique : table.getUniqueConstraints()) {
                if (!primaryHeld || !unique.getColumnNames().containsAll(primaryColumns)) {
                    keys.add(new EnforcedKey(table, unique.getColumnNames(), false));
                }
            }
        }
        return keys;
    }

    /** @return whether this is the table's primary key */
    public boolean isPrimary() {
        return primary;
    }

    /**
     * A row's value of the key.
     *
     * @param row the row
     * @return the values of the key's columns, or null where one of them is NULL
     */
    public List<Object> valueOf(final Row row) {
        return HybridKeys.keyOf(table, columns, row);
    }

    /**
     * Refuses written rows that take one value of the key twice between them, or take one that a written row held
     * before and keeps.
     *
     * @param before each written row as it was, null for a row that is new
     * @param after  each written row as it becomes, in the same order
     * @return the values the written rows take, none of which another row of the table may hold
     */
    public Set<List<Object>> requireDistinct(final List<Row> before, final List<Row> after) {
        final Set<List<Object>> kept = new HashSet<>();
        final List<Row> taking = new ArrayList<>();
        for (int i = 0; i < after.size(); i++) {
            final List<Object> value = valueOf(after.get(i));
            if (value == null) {
                continue;
            }
            if (before.get(i) != null && value.equals(valueOf(before.get(i)))) {
                kept.add(value);
            } else {
                taking.add(after.get(i));
            }
        }
        final Set<List<Object>> taken = new HashSet<>();
        for (final Row row : taking) {
            final List<Object> value = valueOf(row);
            if (kept.contains(value) || !taken.add(value)) {
                throw repeatedBy(row);
            }
        }
        return taken;
    }

    /**
     * Refuses taken values that a row the statement or the transaction leaves alone holds.
     *
     * @param taken   what {@link #requireDistinct} answered
     * @param standing the row left alone
     */
    public void requireNotTaken(final Set<List<Object>> taken, final Row standing) {
        final List<Object> value = taken.isEmpty() ? null : valueOf(standing);
        if (value != null && taken.contains(value)) {
            throw repeatedBy(standing);
        }
    }

    /**
     * The refusal of a row whose value of the key another row holds: a hybrid table's names the index the key builds,
     * an ordinary table's the value.
     *
     * @param row the row
     * @return the refusal
     */
    public RuntimeException repeatedBy(final Row row) {
        if (table.isHybrid()) {
            return new RuntimeException(primary ? HybridKeys.primaryKeyExists()
                : HybridKeys.uniqueViolated(table, String.join("_", columns)));
        }
        final List<Object> values = new ArrayList<>();
        for (final String column : columns) {
            values.add(row.getValue(table.getColumnIndex(column)));
        }
        final Object value = values.size() == 1 ? values.get(0) : values;
        return new RuntimeException(primary ? "Duplicate primary key: " + value
            : "Duplicate unique key on column" + (columns.size() == 1 ? "" : "s") + " '" + String.join(", ", columns)
                + "': " + value);
    }
}
