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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.MaterializedView;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.View;
import dev.frostlake.parser.FrostlakeParser;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What objects of other databases name of a database: a stream's source table, the tables its view reads or the view
 * itself, a materialized view's base table, and a foreign key's referenced table. A statement that holds its database
 * alone and renames, swaps, alters, drops or replaces a table there, or drops the database, changes such an object
 * too - a stream's spelled source, a view's validity, a foreign key - while queries of the other database read it
 * beside the statement. So where anything of the database is named from outside, the statement takes the engine
 * before it changes anything (see EngineDemand). Foreign keys are looked for here only by the ALTER TABLE statements
 * that may re-spell or drop one: a rename, a swap, and a key or a column dropped. DROP TABLE, CREATE OR REPLACE TABLE
 * and DROP DATABASE find them themselves, ahead of their first change, by the walk that finds what they drop (see
 * ForeignKeyDependents): a walk of every table of the account is not made twice for each.
 */
final class OutsideReferences {

    private OutsideReferences() {
    }

    /**
     * Whether a statement that holds its database alone may change objects of other databases: it is an ALTER TABLE,
     * a DROP TABLE or DROP DATABASE, or a CREATE OR REPLACE TABLE, and something of its database is named from
     * outside.
     *
     * @param statement the statement
     * @param database  the database it holds, as the catalog holds its name
     * @param catalog   the catalog
     * @return true where the statement is to take the engine first
     */
    static boolean reached(final FrostlakeParser.StatementContext statement, final String database,
                           final Catalog catalog) {
        return database != null && changesNamedObjects(statement)
            && namedFromOutside(catalog, database, changesForeignKeys(statement));
    }

    private static boolean changesNamedObjects(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.DdlStatementContext ddl = statement.ddlStatement();
        if (ddl == null) {
            return false;
        }
        if (ddl.alterStatement() != null) {
            return ddl.alterStatement().TABLE() != null;
        }
        if (ddl.dropStatement() != null) {
            final int dropped = DatabaseLocalStatements.objectWord(ddl.dropStatement());
            return dropped == FrostlakeParser.TABLE || dropped == FrostlakeParser.DATABASE;
        }
        final FrostlakeParser.CreateStatementContext create = ddl.createStatement();
        return create != null && create.or_replace() != null
            && DatabaseLocalStatements.objectWord(create) == FrostlakeParser.TABLE;
    }

    /**
     * Whether an ALTER TABLE re-spells or drops the foreign keys that name what it changes: a table renamed or
     * swapped, or a column or a key renamed or dropped. The other statements look for them themselves.
     */
    private static boolean changesForeignKeys(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.AlterStatementContext alter = statement.ddlStatement().alterStatement();
        final FrostlakeParser.TableActionContext action = alter == null ? null : alter.tableAction();
        return action != null && (action.RENAME() != null || action.SWAP() != null || action.DROP() != null);
    }

    /**
     * Whether an object of another database names a table or a view of a database: a stream, a materialized view,
     * and, when {@code foreignKeys}, a foreign key.
     */
    private static boolean namedFromOutside(final Catalog catalog, final String database,
                                            final boolean foreignKeys) {
        if (!catalog.hasDatabaseExact(database)) {
            return false;
        }
        final Database held = catalog.databaseExact(database);
        final Set<Object> inside = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (final Schema schema : held.getAllSchemas()) {
            inside.addAll(schema.getTables());
            inside.addAll(schema.getShadowedTables());
            inside.addAll(schema.getViews());
        }
        for (final Database other : catalog.getAllDatabases()) {
            if (other == held) {
                continue;
            }
            for (final Schema schema : other.getAllSchemas()) {
                if (foreignKeys && (referencesDatabase(schema.getTables(), database)
                        || referencesDatabase(schema.getShadowedTables(), database))) {
                    return true;
                }
                for (final Stream stream : schema.getStreams()) {
                    if (names(stream, inside, database)) {
                        return true;
                    }
                }
                for (final MaterializedView view : schema.getMaterializedViews()) {
                    if (database.equals(view.getSourceDatabase())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Whether a foreign key of one of the tables, all of another database, references a table of the database: only a
     * name of three parts reaches out of its own database. The columns are read without copying them.
     */
    private static boolean referencesDatabase(final List<Table> tables, final String database) {
        for (final Table table : tables) {
            for (final ForeignKeyConstraint key : table.getForeignKeys()) {
                if (reachesDatabase(key.getReferencedTable(), database)) {
                    return true;
                }
            }
            for (int i = 0; i < table.columnCount(); i++) {
                if (reachesDatabase(table.columnAt(i).getReferencedTable(), database)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a REFERENCES target, as a foreign key keeps it, names a table in the database. */
    private static boolean reachesDatabase(final String referenced, final String database) {
        if (referenced == null) {
            return false;
        }
        final QualifiedName name = QualifiedName.parse(referenced);
        return name.size() >= 3 && name.part(name.size() - 3).equals(database);
    }

    /** Whether a stream records a table or a view of the database, bound or still only named. */
    private static boolean names(final Stream stream, final Set<Object> inside, final String database) {
        final Table source = stream.getSourceTable();
        final View view = stream.getSourceView();
        if (source != null && inside.contains(source) || view != null && inside.contains(view)) {
            return true;
        }
        final List<Table> bases = stream.getBaseTables();
        if (bases != null) {
            for (final Table base : bases) {
                if (inside.contains(base)) {
                    return true;
                }
            }
        }
        if (source == null && view == null && namesDatabase(stream.getSourceTableName(), database)) {
            return true;
        }
        if (bases == null) {
            for (final String name : stream.getBaseTableNames()) {
                if (namesDatabase(name, database)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a name of three parts, as a stream keeps it, is of the database. */
    private static boolean namesDatabase(final String name, final String database) {
        if (name == null) {
            return false;
        }
        final String[] parts = QualifiedName.parse(name).parts();
        if (parts.length != 3) {
            return false;
        }
        final String first = parts[0];
        return first.length() > 1 && first.startsWith("\"") && first.endsWith("\"")
            ? first.substring(1, first.length() - 1).equals(database)
            : first.toUpperCase(Locale.ROOT).equals(database);
    }
}
