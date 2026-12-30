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

import dev.frostlake.metastore.model.DefaultValueExpression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.metastore.model.TableStructure;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableRowsDiff;
import dev.frostlake.storage.TableRowsState;
import dev.frostlake.storage.TableSnapshot;
import dev.frostlake.storage.TableStorage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A table of a secondary database that a refresh replaces by the same table as its primary has it now: what changed
 * between the two, and how the later one goes on from the earlier one's history. The two are one table to the account -
 * they have one identity - so a table whose changes are tracked keeps its versions over the refresh, which is one more
 * version of it, and a stream that reads it finds the rows the refresh changed.
 */
final class RefreshedTable {

    /** The table as the refresh found it, and its rows. */
    final Table stood;
    final TableStorage stoodRows;
    /** The table as the refresh brings it, and its rows. */
    final Table brought;
    final TableStorage broughtRows;
    /** Whether the refresh changed a row. */
    final boolean changed;
    /** The rows that left, by their identities, and the ones that came; an updated row is in neither. */
    final Map<Long, Row> removed = new HashMap<Long, Row>();
    final List<Long> addedIds = new ArrayList<Long>();
    final List<Row> added = new ArrayList<Row>();
    /** The rows the refresh rewrote: their identities, what they were and what they are. */
    final List<Long> updatedIds = new ArrayList<Long>();
    final List<Row> updatedFrom = new ArrayList<Row>();
    final List<Row> updatedTo = new ArrayList<Row>();
    /** For each column the refresh brings, its place among the columns that stood, or -1 for a new one. */
    private final int[] places;
    private final boolean sameColumns;
    private final Map<Long, Row> broughtById = new HashMap<Long, Row>();

    /**
     * Compares a table with what a refresh brings of it.
     *
     * @param stood       the table as it stands
     * @param stoodRows   its rows
     * @param brought     the table as the refresh brings it
     * @param broughtRows its rows
     * @param sameRows    whether the two are known to hold the same rows, so none is compared
     */
    RefreshedTable(final Table stood, final TableStorage stoodRows, final Table brought,
                   final TableStorage broughtRows, final boolean sameRows) {
        this.stood = stood;
        this.stoodRows = stoodRows;
        this.brought = brought;
        this.broughtRows = broughtRows;
        this.places = placesOf(stood, brought);
        this.sameColumns = isSame(places, stood.columnCount());
        if (!sameRows || !sameColumns) {
            compare();
        }
        this.changed = !removed.isEmpty() || !added.isEmpty() || !updatedIds.isEmpty();
    }

    /** Where each column stood: a column keeps its position for life, whatever its name and its type become. */
    private static int[] placesOf(final Table stood, final Table brought) {
        final Map<Integer, Integer> byPosition = new HashMap<Integer, Integer>();
        for (int i = 0; i < stood.columnCount(); i++) {
            byPosition.put(Integer.valueOf(stood.columnAt(i).getOrdinalPosition()), Integer.valueOf(i));
        }
        final int[] places = new int[brought.columnCount()];
        for (int i = 0; i < places.length; i++) {
            final Integer place = byPosition.get(Integer.valueOf(brought.columnAt(i).getOrdinalPosition()));
            places[i] = place == null ? -1 : place.intValue();
        }
        return places;
    }

    private static boolean isSame(final int[] places, final int width) {
        for (int i = 0; i < places.length; i++) {
            if (places[i] != i) {
                return false;
            }
        }
        return places.length == width;
    }

    private void compare() {
        final TableRowsState before = stoodRows.rowsState();
        final TableRowsState now = broughtRows.rowsState();
        final TableRowsDiff walked = sameColumns && before.idsRise() ? TableRowsDiff.between(before, now) : null;
        final Map<Long, Row> left = new HashMap<Long, Row>();
        if (walked != null) {
            for (final int at : walked.removed()) {
                left.put(Long.valueOf(before.id(at)), before.row(at));
            }
            for (final int at : walked.added()) {
                came(now.id(at), now.row(at), left);
            }
        } else {
            if (!sameColumns) {
                for (int i = 0; i < now.size(); i++) {
                    broughtById.put(Long.valueOf(now.id(i)), now.row(i));
                }
            }
            for (int i = 0; i < before.size(); i++) {
                left.put(Long.valueOf(before.id(i)), inColumnsBrought(before.row(i), before.id(i)));
            }
            for (int i = 0; i < now.size(); i++) {
                came(now.id(i), now.row(i), left);
            }
        }
        removed.putAll(left);
    }

    /** A row of the refresh, told from the row of its identity that stood: a new one, a rewritten one or the same. */
    private void came(final long id, final Row row, final Map<Long, Row> left) {
        final Row was = left.remove(Long.valueOf(id));
        if (was == null) {
            addedIds.add(Long.valueOf(id));
            added.add(row);
        } else if (was != row && !was.getValues().equals(row.getValues())) {
            updatedIds.add(Long.valueOf(id));
            updatedFrom.add(was);
            updatedTo.add(row);
        }
    }

    /**
     * A row that stood, in the columns the refresh brings. A column added on the primary has the value the row has
     * there now, so that the ADD COLUMN by itself changes no row, and its default in a row that is gone.
     */
    private Row inColumnsBrought(final Row row, final long id) {
        if (sameColumns) {
            return row;
        }
        final Row now = broughtById.get(Long.valueOf(id));
        final List<Object> values = new ArrayList<Object>(places.length);
        for (int i = 0; i < places.length; i++) {
            if (places[i] >= 0) {
                values.add(row.getValues().get(places[i]));
            } else {
                values.add(now != null ? now.getValues().get(i) : addedValue(i));
            }
        }
        return new Row(values);
    }

    /** What a row without a value of its own holds in a column the refresh added: a constant default, or NULL. */
    Object addedValue(final int column) {
        final TableColumn added = brought.columnAt(column);
        return added.getDefaultValue() instanceof DefaultValueExpression ? null : added.getDefaultValue();
    }

    /** The places, falling, of the columns that stood and are gone. */
    List<Integer> droppedColumns() {
        final List<Integer> dropped = new ArrayList<Integer>();
        for (int at = stood.columnCount() - 1; at >= 0; at--) {
            boolean kept = false;
            for (final int place : places) {
                kept |= place == at;
            }
            if (!kept) {
                dropped.add(Integer.valueOf(at));
            }
        }
        return dropped;
    }

    /** The places, rising, of the columns the refresh added. */
    List<Integer> addedColumns() {
        final List<Integer> fresh = new ArrayList<Integer>();
        for (int i = 0; i < places.length; i++) {
            if (places[i] < 0) {
                fresh.add(Integer.valueOf(i));
            }
        }
        return fresh;
    }

    /** Gives the table the refresh brings the change tracking and the versions of the table that stood. */
    void continueHistory() {
        brought.restoreChangeTracking(stood.getChangeTrackingSince(), stood.wasWrittenUntracked());
        final List<TableStructure> shapes = stood.structureHistory();
        final TableStructure stoodIn = stood.currentStructure();
        TableStructure standing = null;
        if (sameColumns && stoodIn != null) {
            // The shape stands: it holds the columns of the table that goes on.
            standing = brought.restoredStandingStructure(stoodIn.getFromMillis(), stoodIn.getFromSequence(),
                stoodIn.getHighestOrdinal());
            shapes.remove(stoodIn);
            shapes.add(standing);
        }
        brought.restoreStructureHistory(shapes);
        final List<TableSnapshot> versions = new ArrayList<TableSnapshot>();
        for (final TableSnapshot version : stoodRows.historySnapshots()) {
            versions.add(inColumnsBrought(version, version.layout == stoodIn && standing != null ? standing
                : version.layout));
        }
        if (versions.isEmpty()) {
            final TableRowsState rows = stoodRows.rowsState();
            versions.add(inColumnsBrought(new TableSnapshot(stoodRows.historyStartMillis(),
                stoodRows.historyStartSequence(), rows.rows(), rows.ids()), standing != null ? standing : stoodIn));
        }
        broughtRows.continueHistory(stoodRows, versions);
    }

    private TableSnapshot inColumnsBrought(final TableSnapshot version, final TableStructure layout) {
        if (sameColumns) {
            return layout == version.layout ? version : new TableSnapshot(version.epochMillis, version.sequence,
                version.rows, version.rowIds, layout, version.asTakenRows);
        }
        final List<Row> rows = new ArrayList<Row>(version.rows.size());
        for (int i = 0; i < version.rows.size(); i++) {
            rows.add(inColumnsBrought(version.rows.get(i), version.rowIds.get(i).longValue()));
        }
        return new TableSnapshot(version.epochMillis, version.sequence, rows, version.rowIds, layout,
            version.asTakenRows);
    }
}
