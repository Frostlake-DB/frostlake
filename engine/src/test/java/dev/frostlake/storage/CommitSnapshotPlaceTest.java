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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A commit that changed several tables takes one place in the order time travel reads by: a statement of another
 * session that ends while the commit records its tables is a point before all of them or after all of them.
 */
public class CommitSnapshotPlaceTest {

    @Test
    public void everyTableOfACommitStandsAtOnePlace() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("USE d.PUBLIC");
            final StorageEngine storage = engine.getStorageEngine();
            for (int i = 0; i < 4; i++) {
                engine.execute("CREATE TABLE t" + i + " (k INT)");
            }
            for (int i = 0; i < 4; i++) {
                storage.getTableStorage("D.PUBLIC.T" + i).insert(new Row(Integer.valueOf(i)));
            }
            final long before = SnapshotSequence.current();
            storage.snapshotDirtyTables();
            assertEquals(before + 1, SnapshotSequence.current(), "one number for the four tables");
            for (int i = 0; i < 4; i++) {
                assertEquals(storage.getTableStorage("D.PUBLIC.T0").earliestSnapshotMillis(),
                    storage.getTableStorage("D.PUBLIC.T" + i).earliestSnapshotMillis(), "and one instant");
            }
        } finally {
            engine.shutdown();
        }
    }
}
