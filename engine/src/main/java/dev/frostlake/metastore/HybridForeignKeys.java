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

import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The foreign keys hybrid tables hold their rows to, read from the catalog: a table's own, and those that name a table
 * as their parent. Tables are told apart by the full name their rows are stored by.
 */
public final class HybridForeignKeys {

    private final Catalog catalog;

    /**
     * @param catalog the catalog that holds the tables
     */
    public HybridForeignKeys(final Catalog catalog) {
        this.catalog = catalog;
    }

    /**
     * Every foreign key a table holds: those declared on the table, and the one-column key each column declares with
     * REFERENCES - the same key, spelled on the column (documented). A column's parent is read from the table's
     * schema, and its referenced column is the parent's primary key where the column names none.
     *
     * @param table              the table
     * @param fullyQualifiedName its full name
     * @return the keys
     */
    public List<ForeignKeyConstraint> of(final Table table, final String fullyQualifiedName) {
        final List<ForeignKeyConstraint> keys = new ArrayList<>(table.getForeignKeys());
        String[] home = null;
        for (final TableColumn column : table.getColumns()) {
            if (column.getReferencedTable() == null) {
                continue;
            }
            home = home != null ? home : QualifiedName.parse(fullyQualifiedName).parts();
            if (home.length != 3) {
                break;
            }
            final String[] written = QualifiedName.parse(column.getReferencedTable()).parts();
            final String parent = written.length >= 3 ? column.getReferencedTable()
                : written.length == 2 ? QualifiedName.join(home[0], written[0], written[1])
                : QualifiedName.join(home[0], home[1], written[0]);
            final String referenced = column.getReferencedColumn() != null ? column.getReferencedColumn()
                : primaryKeyColumn(parent);
            if (referenced != null) {
                keys.add(new ForeignKeyConstraint(table.columnForeignKeyConstraintName(column.getName()),
                    Arrays.asList(column.getName()), parent, Arrays.asList(referenced), null, null));
            }
        }
        return keys;
    }

    /**
     * The foreign keys of the hybrid tables of a table's database that name it as their parent, its own on itself
     * included.
     *
     * @param parentName the table's full name
     * @return the keys, each with the table that holds it
     */
    public List<HybridForeignKey> on(final String parentName) {
        final List<HybridForeignKey> found = new ArrayList<>();
        final String[] home = QualifiedName.parse(parentName).parts();
        final Database database = home.length == 3 ? catalog.findDatabase(home[0]) : null;
        if (database == null) {
            return found;
        }
        for (final Schema schema : database.getAllSchemas()) {
            for (final Table child : schema.getTables()) {
                if (!child.isHybrid()) {
                    continue;
                }
                final String childName = QualifiedName.key(home[0], schema.getName(), child.getName());
                for (final ForeignKeyConstraint key : of(child, childName)) {
                    if (parentOf(key).equals(parentName)) {
                        found.add(new HybridForeignKey(child, childName, key));
                    }
                }
            }
        }
        return found;
    }

    /**
     * Refuse a hybrid table whose foreign key names a table that is not hybrid: such keys hold only among hybrid
     * tables (documented). A key on the table itself, and one whose parent is not there, are let by.
     *
     * @param table              the table that holds the keys
     * @param fullyQualifiedName its full name
     */
    public void requireHybridParents(final Table table, final String fullyQualifiedName) {
        if (!table.isHybrid()) {
            return;
        }
        for (final ForeignKeyConstraint key : of(table, fullyQualifiedName)) {
            requireHybridParent(table, fullyQualifiedName, key.getReferencedTable());
        }
    }

    /**
     * Refuse a foreign key of a hybrid table that names a table that is not hybrid.
     *
     * @param table              the table that holds the key
     * @param fullyQualifiedName its full name
     * @param parentName         the key's parent, by its full name
     */
    public void requireHybridParent(final Table table, final String fullyQualifiedName, final String parentName) {
        final String named = QualifiedName.key(QualifiedName.parse(parentName).parts());
        if (!table.isHybrid() || named.equals(fullyQualifiedName)) {
            return;
        }
        final Table parent;
        try {
            parent = catalog.resolveTable(parentName);
        } catch (final RuntimeException gone) {
            return;
        }
        if (parent != table && !parent.isHybrid()) {
            throw new RuntimeException(HybridKeys.AMONG_HYBRID_TABLES);
        }
    }

    /**
     * The parent a key names, by the full name its rows are stored by.
     *
     * @param key the key
     * @return the name
     */
    public static String parentOf(final ForeignKeyConstraint key) {
        return QualifiedName.key(QualifiedName.parse(key.getReferencedTable()).parts());
    }

    /** The first primary-key column of a parent table, or null when it has none or is gone. */
    private String primaryKeyColumn(final String parentName) {
        final Table parent;
        try {
            parent = catalog.resolveTable(parentName);
        } catch (final RuntimeException gone) {
            return null;
        }
        for (final TableColumn column : parent.getColumns()) {
            if (column.isPrimaryKey()) {
                return column.getName();
            }
        }
        return null;
    }
}
