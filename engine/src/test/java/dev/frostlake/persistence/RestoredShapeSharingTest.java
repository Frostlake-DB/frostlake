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
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableStructure;
import dev.frostlake.storage.ChunkedIds;
import dev.frostlake.storage.TableSnapshot;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A copy of the engine's state puts a table's newest shape back holding the table's own columns, as it did where
 * the state was taken, so the copy keeps them once; a change made on the copy then leaves that shape as it was,
 * and a clone as of a point before the change takes it. The copy's history holds its row identities as numbers.
 */
public class RestoredShapeSharingTest {

    private static DatabaseEngine source() {
        final DatabaseEngine engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (a VARCHAR(10) COMMENT 'first', b INT)");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES ('x', 1), ('y', 2)");
        engine.execute("ALTER TABLE d.PUBLIC.t ALTER COLUMN a COMMENT 'second'");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES ('z', 3)");
        return engine;
    }

    private static Table table(final DatabaseEngine engine) {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getTable("T");
    }

    private static Object cell(final DatabaseEngine engine, final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void theNewestShapeOfACopyHoldsTheCopysOwnColumns() throws Exception {
        final DatabaseEngine source = source();
        final DatabaseEngine copy = source.cloneInstance();
        try {
            final Table restored = table(copy);
            final List<TableStructure> shapes = restored.structureHistory();
            assertEquals(table(source).structureHistory().size(), shapes.size());
            assertTrue(shapes.size() >= 2);
            final TableStructure newest = shapes.get(shapes.size() - 1);
            assertSame(restored.getColumns().get(0), newest.getColumns().get(0));
            assertSame(restored.getColumns().get(1), newest.getColumns().get(1));
            assertSame(newest, restored.currentStructure());
            // An older shape is its own copy, as it was saved.
            assertNotSame(restored.getColumns().get(0), shapes.get(0).getColumns().get(0));
            assertEquals("first", shapes.get(0).getColumns().get(0).getComment());
            assertEquals("second", newest.getColumns().get(0).getComment());
        } finally {
            copy.shutdown();
            source.shutdown();
        }
    }

    @Test
    public void aChangeOnTheCopyLeavesTheRestoredShapeAsItWas() throws Exception {
        final DatabaseEngine source = source();
        final DatabaseEngine copy = source.cloneInstance();
        try {
            final TableStructure before = table(copy).currentStructure();
            copy.execute("INSERT INTO d.PUBLIC.t VALUES ('w', 4)");
            final String query = String.valueOf(cell(copy, "SELECT LAST_QUERY_ID(-1)"));
            copy.execute("ALTER TABLE d.PUBLIC.t ALTER COLUMN a COMMENT 'third'");
            copy.execute("ALTER TABLE d.PUBLIC.t ALTER COLUMN a SET DATA TYPE VARCHAR(20)");
            assertEquals("second", before.getColumns().get(0).getComment());
            assertNotSame(table(copy).getColumns().get(0), before.getColumns().get(0));
            copy.execute("CREATE TABLE d.PUBLIC.c CLONE d.PUBLIC.t BEFORE (STATEMENT => '" + query + "')");
            assertEquals("second", cell(copy, "SELECT comment FROM d.information_schema.columns "
                + "WHERE table_name = 'C' AND column_name = 'A'"));
            assertEquals(10L, ((Number) cell(copy, "SELECT character_maximum_length FROM "
                + "d.information_schema.columns WHERE table_name = 'C' AND column_name = 'A'")).longValue());
            assertEquals(3L, ((Number) cell(copy, "SELECT COUNT(*) FROM d.PUBLIC.c")).longValue());
            // The engine the copy was taken from is untouched.
            assertEquals("second", table(source).getColumns().get(0).getComment());
        } finally {
            copy.shutdown();
            source.shutdown();
        }
    }

    @Test
    public void theHistoryOfACopyHoldsItsRowIdentitiesAsNumbers() throws Exception {
        final DatabaseEngine source = source();
        final DatabaseEngine copy = source.cloneInstance();
        try {
            final List<TableSnapshot> points = copy.getStorageEngine().getTableStorage("D.PUBLIC.T").historySnapshots();
            final List<TableSnapshot> were = source.getStorageEngine().getTableStorage("D.PUBLIC.T").historySnapshots();
            assertFalse(points.isEmpty());
            assertEquals(were.size(), points.size());
            for (int i = 0; i < points.size(); i++) {
                assertTrue(points.get(i).rowIds instanceof ChunkedIds);
                assertEquals(were.get(i).rowIds, points.get(i).rowIds);
            }
        } finally {
            copy.shutdown();
            source.shutdown();
        }
    }
}
