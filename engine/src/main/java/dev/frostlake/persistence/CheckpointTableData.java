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

import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableStructure;
import dev.frostlake.storage.MovedPlaces;
import dev.frostlake.storage.RowPlacer;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableSnapshot;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.storage.WrittenRows;

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link TableDataStore} of a write-ahead log's checkpoint: the tables' rows go to the files of rows, those only that
 * the last checkpoint did not write, and what is kept here of a table is where its rows lie. A checkpoint read back is
 * answered from it alike.
 */
final class CheckpointTableData implements TableDataStore, TableRowsWriter {

    /** The runs of places a chunk of 1,024 rows may lie in, on average, before its table is written again whole. */
    private static final int MOST_RUNS_OF_A_CHUNK = 256;

    private final MemoryTableDataStore held;
    private final StorageEngine storageEngine;
    private final long checkpoint;
    private final long lastSuccessful;
    private final RowFilesWriter files;
    private final MovedPlaces moved = new MovedPlaces();
    private final Map<TableStorage, TableDataSnapshot> placed = new IdentityHashMap<TableStorage, TableDataSnapshot>();
    private final Map<TableStorage, WrittenRows> written = new IdentityHashMap<TableStorage, WrittenRows>();

    /**
     * @param storageEngine  the storage the rows are in
     * @param checkpoint     the number of the checkpoint being written
     * @param lastSuccessful the number of the last successful one, whose places alone hold, or -1
     * @param files          writes the rows
     */
    CheckpointTableData(final StorageEngine storageEngine, final long checkpoint, final long lastSuccessful,
                        final RowFilesWriter files) {
        this.held = new MemoryTableDataStore();
        this.storageEngine = storageEngine;
        this.checkpoint = checkpoint;
        this.lastSuccessful = lastSuccessful;
        this.files = files;
    }

    @Override
    public void save(final String database, final String schema, final String table, final TableDataSnapshot data) {
        held.save(database, schema, table, data);
    }

    @Override
    public TableDataSnapshot load(final String database, final String schema, final String table) {
        return held.load(database, schema, table);
    }

    @Override
    public void saveShadowed(final String database, final String schema, final String table,
                             final TableDataSnapshot data) {
        held.saveShadowed(database, schema, table, data);
    }

    @Override
    public TableDataSnapshot loadShadowed(final String database, final String schema, final String table) {
        return held.loadShadowed(database, schema, table);
    }

    @Override
    public TableRowsWriter rowsWriter() {
        return this;
    }

    /** The tables' data, for the checkpoint's state. */
    MemoryTableDataStore held() {
        return held;
    }

    /** What was written of each storage. */
    Map<TableStorage, WrittenRows> written() {
        return written;
    }

    @Override
    public void write(final Table table, final TableStorage storage, final TableDataSnapshot into)
            throws IOException {
        final TableDataSnapshot places = placed(storage);
        into.stored = places.stored;
        into.storedRows = places.storedRows;
        final TableHistorySnapshot history = new TableHistorySnapshot();
        history.startMillis = storage.historyStartMillis();
        history.startSequence = storage.historyStartSequence();
        history.evictedBefore = storage.isHistoryEvicted();
        history.evicted = true;
        // A shape is found by the object it is: every snapshot taken while it stood shares it.
        final Map<TableStructure, Integer> shapes = new IdentityHashMap<TableStructure, Integer>();
        history.structures = new ArrayList<TableStructureSnapshot>();
        for (final TableStructure shape : table.structureHistory()) {
            shapes.put(shape, Integer.valueOf(history.structures.size()));
            history.structures.add(CatalogSnapshotWriter.structureSnapshot(shape));
        }
        history.runPoints = new ArrayList<TableHistoryPoint>();
        final List<TableSnapshot> snapshots = storage.historySnapshots();
        for (int i = 0; i < snapshots.size(); i++) {
            final TableHistoryPoint point = places.history.runPoints.get(i);
            point.layout = snapshots.get(i).layout == null ? null : shapes.get(snapshots.get(i).layout);
            history.runPoints.add(point);
        }
        into.history = history;
    }

    /** The places of a storage's rows: of its history's points, oldest first, and of its own, which come last. */
    private TableDataSnapshot placed(final TableStorage storage) throws IOException {
        TableDataSnapshot places = placed.get(storage);
        if (places != null) {
            return places;
        }
        final WrittenRows before = valid(storage.writtenRows());
        final boolean afresh = before != null && before.runsOfAChunk() > MOST_RUNS_OF_A_CHUNK;
        final RowPlacer placer = new RowPlacer(checkpoint, before, originOf(storage), files, moved, afresh);
        if (afresh) {
            // The table's own rows go first, so that they lie one after the other, the history's not between them.
            final TableRowsState own = storage.rowsState();
            placer.place(own.rows(), own.ids(), false);
        }
        places = new TableDataSnapshot();
        places.stored = new StoredRows();
        places.history = new TableHistorySnapshot();
        places.history.runPoints = new ArrayList<TableHistoryPoint>();
        for (final TableSnapshot snapshot : storage.historySnapshots()) {
            final TableHistoryPoint point = new TableHistoryPoint();
            point.epochMillis = snapshot.epochMillis;
            point.sequence = snapshot.sequence;
            if (snapshot.asTakenRows != snapshot.rows) {
                point.storedTakenRows = places.stored.add(placer.place(snapshot.asTakenRows, snapshot.rowIds, true));
            }
            point.storedRows = places.stored.add(placer.place(snapshot.rows, snapshot.rowIds, false));
            places.history.runPoints.add(point);
        }
        final TableRowsState current = storage.rowsState();
        places.storedRows = places.stored.add(placer.place(current.rows(), current.ids(), false));
        places.stored.whole();
        files.endFrame();
        placed.put(storage, places);
        written.put(storage, placer.written());
        return places;
    }

    /** What is known of the table a clone was filled from: as this checkpoint writes it, where that table stands. */
    private WrittenRows originOf(final TableStorage storage) throws IOException {
        final TableStorage origin = storage.clonedFrom();
        if (origin == null || origin == storage || valid(storage.writtenRows()) != null) {
            return null;
        }
        if (written.get(origin) == null && storageEngine.holds(origin)) {
            placed(origin);
        }
        final WrittenRows now = written.get(origin);
        return now != null ? now : valid(origin.writtenRows());
    }

    /** What a checkpoint wrote, where that is the last successful one: only the files it names are sure to be there. */
    private WrittenRows valid(final WrittenRows rows) {
        return rows != null && rows.checkpoint() == lastSuccessful ? rows : null;
    }

    /** The tables' data of a checkpoint read back, their rows read from the files. */
    static MemoryTableDataStore restored(final CheckpointState state, final LoadedRows rows) {
        for (final TableDataSnapshot table : all(state)) {
            table.stored.readFrom(rows);
        }
        return new MemoryTableDataStore(state.tables, state.shadowed);
    }

    /** The data of every table a checkpoint holds, a hidden one's and a dropped one's included. */
    static List<TableDataSnapshot> all(final CheckpointState state) {
        final List<TableDataSnapshot> all = new ArrayList<TableDataSnapshot>(state.tables.values());
        all.addAll(state.shadowed.values());
        if (state.catalog.droppedObjects != null) {
            for (final DroppedObjectSnapshot dropped : state.catalog.droppedObjects) {
                if (dropped.keptTables != null) {
                    all.addAll(dropped.keptTables.values());
                }
            }
        }
        return all;
    }
}
