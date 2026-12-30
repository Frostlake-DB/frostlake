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


package dev.frostlake.persistence;

import dev.frostlake.config.S3PathResolver;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.CloneReferences;
import dev.frostlake.metastore.PolicyReferences;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.Taggable;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DefaultValueExpression;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.Procedure;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.SequenceDefault;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.TableIds;
import dev.frostlake.metastore.model.Tag;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.View;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Puts a {@link DatabaseCopy} in a secondary database's place in two steps. {@link #build} makes the refreshed
 * content beside the database that stands, reading the copy alone and writing nothing a statement reads; the caller
 * need hold nothing of the engine. {@link #swap} then replaces the standing content by the built one while the
 * engine stands still, in time that grows with the number of objects and not with the rows: a statement finds the
 * content from before the refresh or the refreshed one, never a part of each.
 *
 * <p>What the secondary database itself is stays: its name, its owner, its comment, its parameters and the
 * privileges granted on it and on what it holds, which are recorded by name. What it held that the copy no longer
 * holds is gone after the swap.
 */
final class DatabaseCopyApplier {

    private DatabaseCopyApplier() {
    }

    /**
     * Builds a secondary database's content from a copy.
     *
     * @param copy          the copy
     * @param replicaName   the secondary database's stored name
     * @param catalog       the secondary engine's catalog, which is told what kinds of objects came
     * @param storageEngine the secondary engine's storage, which makes the tables' storage without naming it
     * @param s3Resolver    how a restored object resolves cloud locations
     * @param remembered    the identities the secondary's objects took at earlier refreshes, by the primary's
     * @param owner         the role that owns the secondary database, and what a refresh brings into it
     * @return the content
     * @throws IOException            never: no rows are read from a file
     * @throws ClassNotFoundException never: nothing is deserialized
     */
    static BuiltReplica build(final DatabaseCopy copy, final String replicaName, final Catalog catalog,
                              final StorageEngine storageEngine, final S3PathResolver s3Resolver,
                              final Map<String, String> remembered, final String owner)
            throws IOException, ClassNotFoundException {
        final String primaryName = copy.sourceDatabase();
        final DatabaseSnapshot snapshot = copy.database();
        // Under the primary's name first: what its objects say of each other, they say by that name.
        final Database content = new Database(primaryName);
        // The rows are not read here, and the storage the reader makes is thrown away with its engine. One at a time
        // over a copy: its objects are read under the owner this secondary database gives them.
        synchronized (copy) {
            ReplicatedContent.own(snapshot, owner);
            CatalogSnapshotReader.loadDatabaseContent(new MemoryTableDataStore(), catalog, content, snapshot,
                s3Resolver, new StorageEngine());
        }
        for (final Schema schema : content.getAllSchemas()) {
            if (!"INFORMATION_SCHEMA".equals(schema.getName()) && !holds(snapshot, schema.getName())) {
                // The PUBLIC schema a new database starts with, which the primary has dropped.
                content.dropSchema(schema.getName(), true);
            }
        }
        final BuiltReplica built = new BuiltReplica(content);
        final Map<Long, Table> byPrimaryId = new HashMap<Long, Table>();
        for (final Schema schema : content.storedSchemas()) {
            for (final Table table : schema.allTables()) {
                final long primaryId = table.getTableId();
                byPrimaryId.put(Long.valueOf(primaryId), table);
                // A table of its own in this account, the same one from refresh to refresh.
                final String key = "TABLE:" + primaryId;
                final String kept = remembered.get(key);
                final long id = kept != null ? Long.parseLong(kept) : TableIds.next();
                table.restoreIds(id, id);
                built.identities.put(key, String.valueOf(id));
            }
        }
        bindStreams(snapshot, content, byPrimaryId);
        takeOwnTagIdentities(content, remembered, built);
        if (!primaryName.equals(replicaName)) {
            rename(content, primaryName, replicaName);
        }
        bindSequenceDefaults(content);
        for (final Schema schema : content.storedSchemas()) {
            for (final Table table : schema.allTables()) {
                final TableStorage storage = storageEngine.detachedTable(table);
                final CopiedTable rows = copy.table(schema.getName(), table.getName());
                if (rows != null) {
                    storage.adopt(rows.rows(), rows.ids());
                    // The lists the table's first version takes, made here where nothing is held.
                    storage.rowsState();
                    if (rows.isShared()) {
                        built.rowsShared += rows.rows().size();
                    } else {
                        built.rowsCopied += rows.rows().size();
                    }
                }
                built.storages.put(QualifiedName.key(replicaName, schema.getName(), table.getName()), storage);
            }
        }
        return built;
    }

    private static boolean holds(final DatabaseSnapshot snapshot, final String schemaName) {
        for (final SchemaSnapshot schema : snapshot.schemas) {
            if (schema.name.equals(schemaName)) {
                return true;
            }
        }
        return false;
    }

    /** Binds each stream to the tables it was bound to on the primary, found among the content's own. */
    private static void bindStreams(final DatabaseSnapshot snapshot, final Database content,
                                    final Map<Long, Table> byPrimaryId) {
        for (final SchemaSnapshot schemaSnapshot : snapshot.schemas) {
            if (schemaSnapshot.streams == null || !content.hasSchemaExact(schemaSnapshot.name)) {
                continue;
            }
            final Schema schema = content.schemaExact(schemaSnapshot.name);
            for (final StreamSnapshot saved : schemaSnapshot.streams) {
                if (saved.boundTableIds == null || !schema.hasStream(saved.name)) {
                    continue;
                }
                final List<Table> tables = new ArrayList<Table>();
                for (final Long id : saved.boundTableIds) {
                    final Table table = byPrimaryId.get(id);
                    if (table != null) {
                        tables.add(table);
                    }
                }
                if (tables.size() != saved.boundTableIds.size()) {
                    continue;
                }
                final Stream stream = schema.getStream(saved.name);
                if (stream.getSourceType() == StreamSourceType.TABLE && tables.size() == 1) {
                    stream.bindSourceTable(tables.get(0));
                } else if (stream.getSourceType() == StreamSourceType.VIEW) {
                    stream.bindBaseTables(tables);
                }
            }
        }
    }

    /**
     * Gives the content's tags identities of this account's own, the same from refresh to refresh, and points what
     * the content's objects carry at them.
     */
    private static void takeOwnTagIdentities(final Database content, final Map<String, String> remembered,
                                             final BuiltReplica built) {
        final Map<String, String> ids = new HashMap<String, String>();
        for (final Schema schema : content.storedSchemas()) {
            for (final Tag tag : schema.getTags()) {
                final String key = "TAG:" + tag.getId();
                final String kept = remembered.get(key);
                final String id = kept != null ? kept : new Tag(tag.getName()).getId();
                ids.put(tag.getId(), id);
                built.identities.put(key, id);
                tag.restoreId(id);
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        for (final Schema schema : content.storedSchemas()) {
            remap(schema, ids);
            for (final Table table : schema.allTables()) {
                remap(table, ids);
                for (final TableColumn column : table.columnsView()) {
                    remap(column, ids);
                }
            }
            for (final View view : schema.getViews()) {
                remap(view, ids);
                if (view.getResolvedColumns() != null) {
                    for (final TableColumn column : view.getResolvedColumns()) {
                        remap(column, ids);
                    }
                }
            }
            for (final Stream stream : schema.getStreams()) {
                remap(stream, ids);
            }
            for (final Task task : schema.getTasks()) {
                remap(task, ids);
            }
            for (final Function function : schema.allFunctions()) {
                remap(function, ids);
            }
            for (final Procedure procedure : schema.allProcedures()) {
                remap(procedure, ids);
            }
        }
    }

    private static void remap(final Taggable object, final Map<String, String> ids) {
        final Map<String, String> carried = new HashMap<String, String>(object.getTagValues());
        for (final Map.Entry<String, String> entry : carried.entrySet()) {
            final String own = ids.get(entry.getKey());
            if (own != null && !own.equals(entry.getKey())) {
                object.unsetTag(entry.getKey());
                object.setTag(own, entry.getValue());
            }
        }
    }

    /**
     * Names the content as the secondary database is named: what its objects say of each other by the primary's
     * name - a foreign key, a column default's sequence, a policy set on a table, a materialized view's table, a
     * stream's source - they say by the secondary's. A name a view or a routine reads is text, and stays.
     */
    private static void rename(final Database content, final String primaryName, final String replicaName) {
        content.rename(replicaName);
        final String[] from = {primaryName};
        final String[] to = {replicaName};
        PolicyReferences.repoint(content.getAllSchemas(), null, from, to);
        CloneReferences.repoint(content.getAllSchemas(), from, to);
        for (final Schema schema : content.storedSchemas()) {
            for (final Stream stream : schema.getStreams()) {
                stream.setSourceTableName(renamed(stream.getSourceTableName(), primaryName, replicaName));
                if (!stream.getBaseTableNames().isEmpty()) {
                    final List<String> names = new ArrayList<String>();
                    for (final String name : stream.getBaseTableNames()) {
                        names.add(renamed(name, primaryName, replicaName));
                    }
                    stream.setBaseTableNames(names);
                }
            }
        }
    }

    private static String renamed(final String name, final String primaryName, final String replicaName) {
        if (name == null) {
            return null;
        }
        final String[] parts = QualifiedName.parse(name).parts();
        if (parts.length != 3 || !parts[0].equals(primaryName)) {
            return name;
        }
        return QualifiedName.join(replicaName, parts[1], parts[2]);
    }

    /** Binds each column default that names a sequence of the content in full to that sequence. */
    private static void bindSequenceDefaults(final Database content) {
        for (final Schema schema : content.storedSchemas()) {
            for (final Table table : schema.allTables()) {
                for (final TableColumn column : table.columnsView()) {
                    final Object value = column.getDefaultValue();
                    if (!(value instanceof DefaultValueExpression) || value instanceof SequenceDefault) {
                        continue;
                    }
                    try {
                        final String[] parts =
                            QualifiedName.parse(((DefaultValueExpression) value).getExpressionText()).parts();
                        if (parts.length == 4 && "NEXTVAL".equals(parts[3]) && parts[0].equals(content.getName())
                                && content.hasSchemaExact(parts[1])) {
                            column.setDefaultValue(new SequenceDefault(
                                content.schemaExact(parts[1]).getSequenceExact(parts[2])));
                        }
                    } catch (final RuntimeException notASequence) {
                        continue;
                    }
                }
            }
        }
    }

    /**
     * Replaces a secondary database's content by a built one. The caller holds the engine alone.
     *
     * @param replica       the secondary database, which stays the object it is
     * @param built         the content
     * @param storageEngine the engine's storage
     */
    static void swap(final Database replica, final BuiltReplica built, final StorageEngine storageEngine) {
        for (final Schema old : replica.storedSchemas()) {
            if ("INFORMATION_SCHEMA".equals(old.getName())) {
                continue;
            }
            for (final Table table : old.allTables()) {
                final String key = QualifiedName.key(replica.getName(), old.getName(), table.getName());
                if (storageEngine.getSharedTableStorage(key) != null) {
                    storageEngine.dropTable(key);
                }
            }
            for (final Table hidden : old.getShadowedTables()) {
                storageEngine.dropShadowedTable(QualifiedName.key(replica.getName(), old.getName(), hidden.getName()));
            }
            replica.detachSchema(old.getName());
        }
        for (final Schema fresh : built.content.storedSchemas()) {
            if ("INFORMATION_SCHEMA".equals(fresh.getName())) {
                continue;
            }
            replica.attachSchema(fresh);
            for (final Table table : fresh.allTables()) {
                final String key = QualifiedName.key(replica.getName(), fresh.getName(), table.getName());
                storageEngine.createTable(key, table, built.storages.get(key));
            }
        }
    }
}
