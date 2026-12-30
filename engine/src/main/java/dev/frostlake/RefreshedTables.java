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


package dev.frostlake;

import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.StreamSources;
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.ChangeType;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamRecord;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.metastore.model.StreamVersion;
import dev.frostlake.metastore.model.StreamVersionKind;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.View;
import dev.frostlake.persistence.BuiltReplica;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The tables of a secondary database whose changes are tracked, over one refresh. A refresh puts new table objects in
 * the place of the ones that stood; to the account each is the table it was. So the tracking goes on, whichever side
 * turned it on, the table's versions stay readable, and a stream of another database that reads the table - over a
 * view - stays bound to it and finds the rows the refresh changed, as it finds those of any other write.
 */
final class RefreshedTables {

    private final Database standing;
    private final StorageEngine storage;
    /** The tracked tables that stand, by identity, and the storage of each. */
    private final Map<Long, Table> stood = new HashMap<Long, Table>();
    private final Map<Long, TableStorage> stoodRows = new HashMap<Long, TableStorage>();
    private final Map<Long, RefreshedTable> compared = new LinkedHashMap<Long, RefreshedTable>();
    private final Map<Table, List<Stream>> readers = new IdentityHashMap<Table, List<Stream>>();
    private final Map<String, View> trackedViews = new HashMap<String, View>();

    /**
     * Notes the tracked tables of a secondary database as they stand.
     *
     * @param standing the database
     * @param storage  the engine's storage
     */
    RefreshedTables(final Database standing, final StorageEngine storage) {
        this.standing = standing;
        this.storage = storage;
        for (final Schema schema : standing.storedSchemas()) {
            for (final Table table : schema.allTables()) {
                final TableStorage rows = !table.isChangeTracking() ? null : storage.getSharedTableStorage(
                    QualifiedName.key(standing.getName(), schema.getName(), table.getName()));
                if (rows != null) {
                    stood.put(Long.valueOf(table.getTableId()), table);
                    stoodRows.put(Long.valueOf(table.getTableId()), rows);
                }
            }
            for (final View view : schema.getViews()) {
                if (view.isChangeTracking()) {
                    trackedViews.put(schema.qualifiedName(view.getName()), view);
                }
            }
        }
    }

    /**
     * Compares each tracked table with what the refresh brings of it, which takes its versions over. Only what the
     * refresh brings is written, so this needs no hold of the engine while the tables that stand stay in place.
     *
     * @param built    the content the refresh brings
     * @param sameRows for a storage it brings, the one in place known to hold the very same rows
     */
    void compare(final BuiltReplica built, final Map<TableStorage, TableStorage> sameRows) {
        for (final Schema schema : built.content().storedSchemas()) {
            for (final Table table : schema.allTables()) {
                final Long id = Long.valueOf(table.getTableId());
                final TableStorage rows = built.storageOf(
                    QualifiedName.key(standing.getName(), schema.getName(), table.getName()));
                if (rows != null && stood.containsKey(id)) {
                    final RefreshedTable refreshed = new RefreshedTable(stood.get(id), stoodRows.get(id), table,
                        rows, sameRows.get(rows) == stoodRows.get(id));
                    refreshed.continueHistory();
                    compared.put(id, refreshed);
                }
            }
        }
    }

    /** Whether another look at the same database found the tables this one did. */
    boolean foundWhat(final RefreshedTables now) {
        if (!stoodRows.keySet().equals(now.stoodRows.keySet())) {
            return false;
        }
        for (final Map.Entry<Long, TableStorage> each : stoodRows.entrySet()) {
            if (now.stoodRows.get(each.getKey()) != each.getValue()
                    || now.stood.get(each.getKey()) != stood.get(each.getKey())) {
                return false;
            }
        }
        return true;
    }

    /** Finds the streams of the other databases that read the tables, before the refresh takes the tables' names. */
    void findReaders(final Catalog catalog) {
        if (compared.isEmpty()) {
            return;
        }
        for (final RefreshedTable table : compared.values()) {
            readers.put(table.stood, new ArrayList<Stream>());
        }
        for (final Database database : catalog.getAllDatabases()) {
            if (database == standing) {
                continue;
            }
            for (final Schema schema : database.storedSchemas()) {
                for (final Stream stream : schema.getStreams()) {
                    note(catalog, schema, stream);
                }
                for (final Alert alert : schema.getAlerts()) {
                    if (alert.getNewDataWatch() != null) {
                        note(catalog, schema, alert.getNewDataWatch().getArrivals());
                    }
                }
            }
        }
    }

    private void note(final Catalog catalog, final Schema home, final Stream stream) {
        final List<Table> bound = new ArrayList<Table>();
        if (stream.getSourceType() == StreamSourceType.TABLE) {
            // A stream not bound yet is bound by its source's name, which still reads the table that stands.
            bound.add(stream.getSourceTable() != null ? stream.getSourceTable()
                : StreamSources.sourceOf(catalog, home, stream));
        } else if (stream.getSourceType() == StreamSourceType.VIEW) {
            final List<Table> bases = stream.getBaseTables() != null ? stream.getBaseTables()
                : StreamSources.baseTablesOf(catalog, stream);
            if (bases != null) {
                bound.addAll(bases);
            }
        }
        if (stream.getShownTables() != null) {
            bound.addAll(stream.getShownTables());
        }
        for (final Table table : bound) {
            final List<Stream> reading = readers.get(table);
            if (reading != null && !reading.contains(stream)) {
                reading.add(stream);
            }
        }
    }

    /**
     * Lets the tables the refresh brought go on as the ones that stood, once they are in place; the calling thread
     * holds the engine alone.
     *
     * @param built the content in place
     */
    void goOn(final BuiltReplica built) {
        final Set<TableStorage> written = new HashSet<TableStorage>();
        for (final Schema schema : built.content().storedSchemas()) {
            for (final Table table : schema.allTables()) {
                final TableStorage rows = built.storageOf(
                    QualifiedName.key(standing.getName(), schema.getName(), table.getName()));
                final RefreshedTable known = compared.get(Long.valueOf(table.getTableId()));
                if (known == null && table.isChangeTracking()) {
                    // Tracked here from this refresh on: the primary's place is one of another account's order.
                    table.restoreChangeTracking(SnapshotSequence.mark(), false);
                }
                if (rows != null && (known == null || known.changed)) {
                    written.add(rows);
                }
            }
            for (final View view : schema.getViews()) {
                final View was = trackedViews.get(schema.qualifiedName(view.getName()));
                if (was != null && was.getDefinition().equals(view.getDefinition())) {
                    view.setChangeTracking(true);
                }
            }
        }
        final long number = SnapshotSequence.beginCommit();
        try {
            for (final RefreshedTable table : compared.values()) {
                final List<Stream> reading = readers.get(table.stood);
                for (final Stream stream : reading == null ? new ArrayList<Stream>() : reading) {
                    rebind(stream, table);
                    follow(stream, table, number);
                }
            }
        } finally {
            SnapshotSequence.endCommit();
        }
        storage.snapshotTogether(written);
    }

    /** Binds a stream to the table in the place of the one that stood. */
    private static void rebind(final Stream stream, final RefreshedTable table) {
        if (stream.getSourceTable() == table.stood) {
            stream.bindSourceTable(table.brought);
        }
        if (stream.getBaseTables() != null) {
            stream.bindBaseTables(replaced(stream.getBaseTables(), table));
        }
        if (stream.getShownTables() != null) {
            stream.showOn(replaced(stream.getShownTables(), table));
        }
    }

    private static List<Table> replaced(final List<Table> tables, final RefreshedTable by) {
        final List<Table> now = new ArrayList<Table>(tables.size());
        for (final Table table : tables) {
            now.add(table == by.stood ? by.brought : table);
        }
        return now;
    }

    /** Records what the refresh changed of a table in a stream that reads it, as the write of one statement. */
    private void follow(final Stream stream, final RefreshedTable table, final long number) {
        if (stream.getSourceTable() != table.brought
                && (stream.getBaseTables() == null || !stream.getBaseTables().contains(table.brought))) {
            // It only lists the table, and reads another.
            return;
        }
        final String tag = table.stood.getName().toUpperCase(Locale.ROOT);
        final String from = stream.getSourceType() == StreamSourceType.VIEW ? tag : null;
        for (final Integer dropped : table.droppedColumns()) {
            stream.dropColumnSlot(dropped.intValue(), from);
        }
        int width = table.stood.columnCount() - table.droppedColumns().size();
        for (final Integer added : table.addedColumns()) {
            stream.appendColumnSlot(++width, table.addedValue(added.intValue()), from);
        }
        if (!table.changed) {
            return;
        }
        for (int i = 0; i < table.updatedIds.size(); i++) {
            final long id = table.updatedIds.get(i).longValue();
            stream.addRecord(new StreamRecord(table.updatedFrom.get(i).getValues(), ChangeType.DELETE, true, id, tag));
            stream.addRecord(new StreamRecord(table.updatedTo.get(i).getValues(), ChangeType.INSERT, true, id, tag));
        }
        for (final Map.Entry<Long, Row> gone : table.removed.entrySet()) {
            stream.addRecord(new StreamRecord(gone.getValue().getValues(), ChangeType.DELETE, false,
                gone.getKey().longValue(), tag));
        }
        for (int i = 0; i < table.added.size(); i++) {
            stream.addRecord(new StreamRecord(table.added.get(i).getValues(), ChangeType.INSERT, false,
                table.addedIds.get(i).longValue(), tag));
        }
        final Schema holder = holderOf(table.brought);
        if (holder != null) {
            final boolean onlyInserts = table.removed.isEmpty() && table.updatedIds.isEmpty();
            stream.addVersion(new StreamVersion(holder.qualifiedName(table.brought.getName()),
                LocalDateTime.ofInstant(StatementClock.instant(), ZoneOffset.UTC),
                onlyInserts ? StreamVersionKind.INSERT : StreamVersionKind.MERGE, table.broughtRows.getRowCount(),
                table.stoodRows.getRowCount(), table.added.size(), number));
        }
    }

    private Schema holderOf(final Table table) {
        for (final Schema schema : standing.storedSchemas()) {
            if (schema.allTables().contains(table)) {
                return schema;
            }
        }
        return null;
    }
}
