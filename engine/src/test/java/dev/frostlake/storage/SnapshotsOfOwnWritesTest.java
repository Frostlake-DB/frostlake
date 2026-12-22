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
package dev.frostlake.storage;

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A statement takes the time-travel snapshots of the tables it wrote itself. Another session's statement that ends
 * while this one is part-way through its writes - a query reading beside it - takes none of them, or a point in the
 * table's history would hold half a statement.
 */
public class SnapshotsOfOwnWritesTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("USE d.PUBLIC");
        engine.execute("CREATE TABLE t (k INT)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    @Test
    public void anotherThreadsStatementEndLeavesTheTableUnsnapshotted() throws InterruptedException {
        final StorageEngine storage = engine.getStorageEngine();
        final TableStorage table = storage.getTableStorage("D.PUBLIC.T");
        final int before = table.getSnapshots().size();
        // This thread is part-way through a statement's writes.
        table.insert(new Row(Long.valueOf(1)));
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                // What another session's statement does as it ends.
                storage.snapshotDirtyTables();
            }
        });
        other.start();
        BoundedWait.join(other);
        assertEquals(before, table.getSnapshots().size(), "the other statement wrote nothing of this table");
        table.insert(new Row(Long.valueOf(2)));
        storage.snapshotDirtyTables();
        assertEquals(before + 1, table.getSnapshots().size(), "the statement that wrote it takes one snapshot");
        assertEquals(2, table.getSnapshots().get(table.getSnapshots().size() - 1).rows.size());
    }
}
