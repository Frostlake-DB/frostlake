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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.metastore.StreamSources;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.ForeignKeyConstraint;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.Tag;
import dev.frostlake.storage.RowReads;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableStorage;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes a {@link DatabaseCopy} of one database in two steps. {@link #look} runs while the engine stands still and
 * takes what cannot be read later: the database's objects and, of each table, the list of its rows as it stands,
 * which is a reference and no copy. Every table's list is of that one moment, and so is every sequence's position:
 * only what transactions had committed by then is in them. {@link #finish} runs holding nothing: it leaves out what
 * does not replicate, refuses a database whose references leave it, and makes the copy.
 */
final class DatabaseCopyTaker {

    /** Counts the looks of this process, so that of two copies of one engine's run the later one is told. */
    private static final AtomicLong LOOKS = new AtomicLong();

    private DatabaseCopyTaker() {
    }

    /**
     * Takes what the copy is made of. The caller holds the engine so that no statement changes the database's
     * objects or applies a change to its rows meanwhile; the time this takes grows with the number of objects, the
     * streams' pending changes among them, and not with the rows of the tables.
     *
     * @param catalog       the catalog
     * @param storageEngine the storage
     * @param databaseName  the database's stored name
     * @return what was taken
     */
    static DatabaseCopyLook look(final Catalog catalog, final StorageEngine storageEngine,
                                 final String databaseName) {
        final Database database = catalog.databaseExact(databaseName);
        final DatabaseCopyLook look = new DatabaseCopyLook(database.getName(), Instant.now());
        look.sequence = LOOKS.incrementAndGet();
        // As no session's: a schema lists to a session only its own temporary tables, and a hidden permanent table
        // is told from the temporary one that hides it.
        final Long session = StatementSession.current();
        StatementSession.unbind();
        try {
            // The rows first: a request that shares the engine's data shares each table's, stream's and dynamic
            // table's rows from here to the end of the look, so what is read of them afterwards - a table's last
            // change, a stream's records, a dynamic table's refresh - is of the rows taken here.
            final Map<Table, Schema> own = new IdentityHashMap<Table, Schema>();
            for (final Schema schema : database.storedSchemas()) {
                for (final Table table : schema.getTables()) {
                    own.put(table, schema);
                    takeRows(look, storageEngine, schema, table, false);
                }
                for (final Table hidden : schema.getShadowedTables()) {
                    own.put(hidden, schema);
                    takeRows(look, storageEngine, schema, hidden, true);
                }
                for (final Stream stream : schema.getStreams()) {
                    RowReads.reading(stream);
                }
                for (final DynamicTable dynamicTable : schema.getDynamicTables()) {
                    RowReads.reading(dynamicTable);
                }
            }
            try {
                look.snapshot = CatalogSnapshotWriter.saveDatabase(catalog, database, storageEngine, null);
            } catch (final IOException unreachable) {
                // Nothing is written: no rows are saved here.
                throw new IllegalStateException(unreachable);
            }
            for (final Schema schema : database.storedSchemas()) {
                for (final Stream stream : schema.getStreams()) {
                    judgeStream(look, catalog, schema, stream, own);
                }
            }
            judgeOutside(look, catalog, database);
        } finally {
            StatementSession.bind(session);
        }
        return look;
    }

    private static void takeRows(final DatabaseCopyLook look, final StorageEngine storageEngine, final Schema schema,
                                 final Table table, final boolean hidden) {
        final String key = DatabaseCopyLook.key(schema.getName(), table.getName());
        if (!hidden && (table.getExternalMetadata() != null || table.isEventTable() || table.isHybrid()
                || table.getIcebergMetadata() != null)) {
            look.unreplicatedTables.add(key);
        }
        if (table.isTemporary()) {
            return;
        }
        final String qualified = QualifiedName.key(schema.getDatabaseName(), schema.getName(), table.getName());
        final TableStorage storage = hidden ? (storageEngine.hasShadowedTable(qualified)
            ? storageEngine.getShadowedTableStorage(qualified) : null) : storageEngine.getSharedTableStorage(qualified);
        if (storage == null) {
            return;
        }
        RowReads.reading(storage);
        (hidden ? look.hiddenRows : look.rows).put(key, storage.rowsState());
        (hidden ? look.hiddenWriteMarks : look.writeMarks).put(key, Long.valueOf(storage.writeMark()));
    }

    /** Notes a stream whose source the copy cannot hold: one dropped, in another database, or of no replicated kind. */
    private static void judgeStream(final DatabaseCopyLook look, final Catalog catalog, final Schema home,
                                    final Stream stream, final Map<Table, Schema> own) {
        final String referring = "STREAM " + home.qualifiedName(stream.getName());
        final List<Table> sources = new ArrayList<Table>();
        if (stream.getSourceType() == StreamSourceType.TABLE) {
            Table source = stream.getSourceTable();
            if (source == null || !own.containsKey(source)) {
                source = StreamSources.sourceOf(catalog, home, stream);
            }
            if (source == null) {
                look.dangling.add(new String[] {"TABLE " + StreamSources.completed(home, stream.getSourceTableName()),
                    referring});
                return;
            }
            sources.add(source);
        } else if (stream.getSourceType() == StreamSourceType.VIEW) {
            final List<Table> bases = StreamSources.baseTablesOf(catalog, stream);
            if (bases == null) {
                look.dangling.add(new String[] {"TABLE " + StreamSources.missingBaseOf(catalog, stream), referring});
                return;
            }
            sources.addAll(bases);
            final Schema viewHome = StreamSources.viewHomeOf(catalog, home, stream);
            if (viewHome != null && !look.database.equals(viewHome.getDatabaseName())) {
                look.dangling.add(new String[] {"VIEW " + StreamSources.completed(home, stream.getSourceTableName()),
                    referring});
                return;
            }
        } else if (stream.getSourceType() == StreamSourceType.STAGE) {
            // A stage does not replicate with its database, so neither does what a stream tells of its files.
            look.dangling.add(new String[] {"STAGE " + StreamSources.completed(home, stream.getSourceTableName()),
                referring});
            return;
        } else {
            final String[] parts = QualifiedName.parse(StreamSources.completed(home, stream.getSourceTableName()))
                .parts();
            if (parts.length == 3 && !look.database.equals(parts[0])) {
                look.dangling.add(new String[] {"DYNAMIC TABLE " + QualifiedName.join(parts), referring});
            }
            return;
        }
        for (final Table source : sources) {
            final Schema holder = own.containsKey(source) ? own.get(source) : StreamSources.holderOf(catalog, source);
            if (holder == null || !look.database.equals(holder.getDatabaseName())
                    || source.getExternalMetadata() != null || source.isEventTable() || source.isHybrid()
                    || source.getIcebergMetadata() != null || source.isTemporary()) {
                look.dangling.add(new String[] {"TABLE " + (holder == null ? source.getName()
                    : holder.qualifiedName(source.getName())), referring});
            }
        }
    }

    /**
     * Notes what stands outside the database and ties it to the account: the tags of other databases, whose
     * identities an assignment inside may hold; a foreign key a table of another database holds on one of its
     * tables; and one of its policies set on the account or on a user.
     */
    private static void judgeOutside(final DatabaseCopyLook look, final Catalog catalog, final Database database) {
        // Each database is read as it stands: a request that shares the engine shares each from here on.
        for (final Database other : catalog.readAllDatabases()) {
            if (other == database) {
                continue;
            }
            for (final Schema schema : other.storedSchemas()) {
                for (final Tag tag : schema.getTags()) {
                    look.tagsElsewhere.add(tag.getId());
                }
                final List<Table> tables = schema.allTables();
                for (final Table table : tables) {
                    for (final ForeignKeyConstraint key : table.getForeignKeys()) {
                        noteKeyInto(look, key.getReferencedTable(), schema, table);
                    }
                    for (final TableColumn column : table.columnsView()) {
                        if (column.getReferencedTable() != null) {
                            noteKeyInto(look, column.getReferencedTable(), schema, table);
                        }
                    }
                }
            }
        }
        for (final Map.Entry<String, String> attached : catalog.getSecurityObjects().attachments().entrySet()) {
            final String policy = attached.getValue();
            if (policy == null) {
                continue;
            }
            final String[] parts = QualifiedName.parse(policy).parts();
            if (parts.length == 3 && look.database.equals(parts[0])) {
                look.dangling.add(new String[] {"POLICY " + policy, "ACCOUNT"});
            }
        }
    }

    private static void noteKeyInto(final DatabaseCopyLook look, final String referenced, final Schema holder,
                                    final Table referring) {
        if (referenced == null) {
            return;
        }
        final String[] parts = QualifiedName.parse(referenced).parts();
        if (parts.length == 3 && look.database.equals(parts[0])) {
            look.dangling.add(new String[] {"TABLE " + QualifiedName.join(parts),
                "TABLE " + holder.qualifiedName(referring.getName())});
        }
    }

    /**
     * Makes the copy of what {@link #look} took, holding nothing of the engine.
     *
     * @param look         what was taken
     * @param organization the engine's organization
     * @param account      the engine's account
     * @param run          what tells this run of the engine from another
     * @return the copy
     * @throws DanglingReferencesException when something in the database refers to what the copy cannot hold
     */
    static DatabaseCopy finish(final DatabaseCopyLook look, final String organization, final String account,
                               final String run) {
        final ReplicatedContent content = new ReplicatedContent(look);
        content.keepWhatReplicates();
        final List<String[]> dangling = new ArrayList<String[]>(look.dangling);
        dangling.addAll(content.dangling());
        if (!dangling.isEmpty()) {
            throw new DanglingReferencesException(ReplicatedContent.refusal(dangling));
        }
        final DatabaseCopy copy = new DatabaseCopy(organization, account, look.database, run, look.sequence, look.takenAt,
            look.snapshot);
        for (final SchemaSnapshot schema : look.snapshot.schemas) {
            for (final TableSnapshot table : schema.tables) {
                final String key = DatabaseCopyLook.key(schema.name, table.name);
                final boolean hidden = content.wasHidden(key);
                final TableRowsState state = hidden ? look.hiddenRows.get(key)
                    : look.rows.get(key);
                if (state == null) {
                    continue;
                }
                final Long mark = hidden ? look.hiddenWriteMarks.get(key) : look.writeMarks.get(key);
                copy.add(new CopiedTable(schema.name, table.name, state.rows(), state.ids(), mark.longValue(), true));
            }
        }
        return copy;
    }
}
