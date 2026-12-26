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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableSnapshot;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table's time-travel points hold the rows a statement left alone once between them, saved and restored too: a
 * point took a number for every row of the table in a checkpoint, and a list of the whole table after a restart.
 */
public class RestoredHistorySharesRowsTest {

    private static final int ROWS = 5000;

    private static DatabaseEngine engine() {
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(new Properties()));
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT, v VARCHAR)");
        engine.execute("INSERT INTO d.PUBLIC.t SELECT SEQ4(), 'v' FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (-1, 'one')");
        engine.execute("UPDATE d.PUBLIC.t SET v = 'changed' WHERE i = 2500");
        engine.execute("DELETE FROM d.PUBLIC.t WHERE i = 4000");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (-2, 'two')");
        return engine;
    }

    private static TableStorage storage(final DatabaseEngine engine) {
        return engine.getStorageEngine().getTableStorage("D.PUBLIC.T");
    }

    private static TableHistorySnapshot saved(final DatabaseEngine engine) {
        final Table table = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getTable("T");
        final List<Long> ids = new ArrayList<Long>();
        final List<Row> rows = storage(engine).scanWithIds(ids);
        return CatalogSnapshotWriter.buildHistory(table, storage(engine), rows, ids);
    }

    private static List<List<Object>> contents(final List<TableSnapshot> points) {
        final List<List<Object>> all = new ArrayList<List<Object>>();
        for (final TableSnapshot point : points) {
            final List<Object> held = new ArrayList<Object>();
            held.add(Long.valueOf(point.sequence));
            for (int i = 0; i < point.rows.size(); i++) {
                held.add(point.rows.get(i).getValues());
            }
            all.add(held);
        }
        return all;
    }

    @Test
    public void aPointIsSavedAsAFewRuns() {
        final DatabaseEngine engine = engine();
        try {
            final TableHistorySnapshot history = saved(engine);
            assertEquals(storage(engine).historySnapshots().size(), history.runPoints.size());
            assertEquals(2, history.pastRows.size(), "the updated row as it was, and the deleted one");
            for (final TableHistoryPoint point : history.runPoints) {
                assertTrue(point.rows.isEmpty());
                assertTrue(point.runs.length <= 10, "runs of a point: " + point.runs.length);
            }
            assertTrue(history.evicted && history.points.isEmpty(), "an engine that knows no runs refuses the points");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void restoredPointsShareTheirChunksAndHoldTheSameRows() throws Exception {
        final DatabaseEngine engine = engine();
        try {
            final DatabaseEngine copy = engine.cloneInstance();
            try {
                final List<TableSnapshot> before = storage(engine).historySnapshots();
                final List<TableSnapshot> after = storage(copy).historySnapshots();
                assertEquals(contents(before), contents(after));
                for (int p = 1; p < after.size(); p++) {
                    for (int from = 0; from < after.get(p).rows.size(); from += 1024) {
                        assertEquals(before.get(p).sharedFrom(from, before.get(p - 1)),
                            after.get(p).sharedFrom(from, after.get(p - 1)), "point " + p + ", row " + from);
                    }
                }
                assertEquals(1024, after.get(after.size() - 1).sharedFrom(0, after.get(1)));
            } finally {
                copy.shutdown();
            }
        } finally {
            engine.shutdown();
        }
    }

    /** A snapshot of a former version names every row's place. */
    @Test
    public void aHistorySavedWithEveryPlaceIsStillRead() {
        final DatabaseEngine engine = engine();
        try {
            final Table table = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getTable("T");
            final List<List<Object>> before = contents(storage(engine).historySnapshots());
            final TableHistorySnapshot history = saved(engine);
            for (final TableHistoryPoint point : history.runPoints) {
                for (final int place : PlaceRuns.places(point.runs)) {
                    point.rows.add(Integer.valueOf(place));
                }
                point.runs = null;
            }
            history.points = history.runPoints;
            history.runPoints = null;
            history.evicted = history.evictedBefore;
            CatalogSnapshotReader.restoreHistory(storage(engine), table, history, true);
            assertEquals(before, contents(storage(engine).historySnapshots()));
            assertEquals(history.evicted, storage(engine).isHistoryEvicted());
        } finally {
            engine.shutdown();
        }
    }
}
