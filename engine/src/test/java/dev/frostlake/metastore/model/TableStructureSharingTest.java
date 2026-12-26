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
package dev.frostlake.metastore.model;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.types.NumericType;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table's newest shape holds the table's own columns while they stand as it has them, and keeps each as it was the
 * moment it changes; an older shape never follows the live columns.
 */
public class TableStructureSharingTest {

    private static Table table() {
        return new Table("T", Arrays.asList(
            new TableColumn("A", NumericType.INTEGER, true, null, false, false, false),
            new TableColumn("B", NumericType.INTEGER, true, null, false, false, false)), false);
    }

    @Test
    public void aShapeThatStandsHoldsTheLiveColumns() {
        final Table table = table();
        table.seedStructure(1L, 1L);
        final List<TableColumn> held = table.currentStructure().getColumns();
        assertSame(table.getColumns().get(0), held.get(0));
        assertSame(table.getColumns().get(1), held.get(1));
    }

    @Test
    public void aChangedColumnLeavesTheShapeAsItWas() {
        final Table table = table();
        table.seedStructure(1L, 1L);
        final TableStructure first = table.currentStructure();
        final TableColumn live = table.getColumns().get(0);
        live.setComment("changed");
        assertNotSame(live, first.getColumns().get(0));
        assertNull(first.getColumns().get(0).getComment());
        assertSame(table.getColumns().get(1), first.getColumns().get(1));

        table.recordStructure();
        final TableStructure second = table.currentStructure();
        assertNotSame(first, second);
        assertEquals("changed", second.getColumns().get(0).getComment());
        // The shape that gave way follows the live columns no more, the one that stood unchanged included.
        table.getColumns().get(1).setComment("later");
        live.setNullable(false);
        assertNull(first.getColumns().get(1).getComment());
        assertTrue(first.getColumns().get(0).isNullable());
        assertTrue(second.getColumns().get(0).isNullable());
        assertNull(second.getColumns().get(1).getComment());
    }

    @Test
    public void aTimeTravelReadAndACloneTakeTheShapeBeforeAChange() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE tss");
            engine.execute("CREATE SCHEMA tss.s");
            engine.execute("CREATE TABLE tss.s.t (a VARCHAR(10) COMMENT 'first', b INT)");
            engine.execute("INSERT INTO tss.s.t VALUES ('x', 1)");
            engine.execute("ALTER TABLE tss.s.t ALTER COLUMN a COMMENT 'second'");
            final String query = String.valueOf(engine.executeQuery("SELECT LAST_QUERY_ID(-2)")
                .getRows().get(0).getValue(0));
            engine.execute("ALTER TABLE tss.s.t ALTER COLUMN a SET DATA TYPE VARCHAR(20)");
            engine.execute("CREATE TABLE tss.s.c CLONE tss.s.t BEFORE (STATEMENT => '" + query + "')");
            assertEquals("first", engine.executeQuery("SELECT comment FROM tss.information_schema.columns "
                + "WHERE table_name = 'C' AND column_name = 'A'").getRows().get(0).getValue(0));
            assertEquals(10L, ((Number) engine.executeQuery("SELECT character_maximum_length FROM "
                + "tss.information_schema.columns WHERE table_name = 'C' AND column_name = 'A'")
                .getRows().get(0).getValue(0)).longValue());
            assertEquals("second", engine.executeQuery("SELECT comment FROM tss.information_schema.columns "
                + "WHERE table_name = 'T' AND column_name = 'A'").getRows().get(0).getValue(0));
        } finally {
            engine.shutdown();
        }
    }
}
