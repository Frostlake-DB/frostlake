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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table file a snapshot kept under the table's joined name, before files named the table they hold, is restored
 * only when it can belong to that table alone: two tables of the snapshot taking the same joined name refuse it, and
 * a joined name that would lead out of the tables directory is never read.
 */
public class LegacyTableFileTest {

    @TempDir
    Path dir;

    /** A catalog snapshot holding the given tables, each as {database, schema, table}. */
    private static CatalogSnapshot snapshotOf(final String[]... tables) {
        final CatalogSnapshot snapshot = new CatalogSnapshot();
        for (final String[] names : tables) {
            final DatabaseSnapshot db = new DatabaseSnapshot();
            db.name = names[0];
            final SchemaSnapshot schema = new SchemaSnapshot();
            schema.name = names[1];
            final TableSnapshot table = new TableSnapshot();
            table.name = names[2];
            schema.tables.add(table);
            db.schemas.add(schema);
            snapshot.databases.add(db);
        }
        return snapshot;
    }

    /** Writes rows under a file name as a snapshot before files named their table did: no table recorded. */
    private static void writeLegacy(final Path file, final Object value) throws IOException {
        final TableDataSnapshot data = new TableDataSnapshot();
        final List<Object> row = Collections.singletonList(value);
        data.rows.add(row);
        try (ObjectOutputStream out = new ObjectOutputStream(new FileOutputStream(file.toFile()))) {
            out.writeObject(data);
        }
    }

    @Test
    public void aJoinedNameOfOneTableIsRestored() throws IOException, ClassNotFoundException {
        writeLegacy(dir.resolve(DiskTableDataStore.formerFileName("A", "B_C", "T")), "mine");
        final DiskTableDataStore store = new DiskTableDataStore(dir, snapshotOf(new String[] {"A", "B_C", "T"}));
        final TableDataSnapshot data = store.load("A", "B_C", "T");
        assertNotNull(data);
        assertEquals("mine", data.rows.get(0).get(0));
    }

    @Test
    public void aJoinedNameTwoTablesTakeIsRefused() throws IOException {
        writeLegacy(dir.resolve(DiskTableDataStore.formerFileName("A", "B_C", "T")), "whose");
        final DiskTableDataStore store = new DiskTableDataStore(dir,
            snapshotOf(new String[] {"A_B", "C", "T"}, new String[] {"A", "B_C", "T"}));
        for (final String[] names : new String[][] {{"A_B", "C", "T"}, {"A", "B_C", "T"}}) {
            final IOException refused = assertThrows(IOException.class, new Executable() {
                @Override
                public void execute() throws IOException, ClassNotFoundException {
                    store.load(names[0], names[1], names[2]);
                }
            });
            assertTrue(refused.getMessage().contains("cannot be told apart"), refused.getMessage());
        }
    }

    @Test
    public void aJoinedNameLeadingOutOfTheDirectoryIsNotRead() throws IOException, ClassNotFoundException {
        final Path tables = Files.createDirectory(dir.resolve("tables"));
        // X__/../../outside.dat leads from the tables directory to its parent.
        writeLegacy(dir.resolve("outside.dat"), "not this table's");
        final String table = "/../../outside";
        assertEquals(dir.resolve("outside.dat").normalize(),
            tables.resolve(DiskTableDataStore.formerFileName("X", "", table)).normalize());
        final DiskTableDataStore store = new DiskTableDataStore(tables, snapshotOf(new String[] {"X", "", table}));
        assertNull(store.load("X", "", table));
    }
}
