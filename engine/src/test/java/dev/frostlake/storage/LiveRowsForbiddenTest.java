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

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread that computes from rows it took earlier, holding nothing of the engine, may read no table's rows as they
 * stand: such a read is refused, and the thread is told afterwards that there was one. The rows it took - a table's
 * state - stay what they were while the table is written. Storage internals, so the class is embedded-only.
 */
public class LiveRowsForbiddenTest extends BaseDatabaseTest {

    private TableStorage storage;

    @BeforeEach
    public void createTable() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine's storage holds");
        engine.execute("CREATE TABLE lrf (k INT, v VARCHAR)");
        engine.execute("INSERT INTO lrf VALUES (1, 'a'), (2, 'b')");
        storage = engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA.LRF");
    }

    @Test
    public void aReadOfRowsAsTheyStandIsRefusedAndTold() {
        final Object readSet = StatementReadSet.forbidLiveRows();
        final boolean reached;
        try {
            assertTrue(StatementReadSet.liveRowsForbidden());
            assertEquals("A computation over rows taken earlier reached the rows of table LRF as they stand",
                assertThrows(IllegalStateException.class, new Executable() {
                    @Override
                    public void execute() {
                        storage.scan();
                    }
                }).getMessage());
            assertThrows(IllegalStateException.class, new Executable() {
                @Override
                public void execute() {
                    storage.getRowCount();
                }
            });
        } finally {
            reached = StatementReadSet.allowLiveRows(readSet);
        }
        assertTrue(reached, "the thread reached rows as they stand");
        assertFalse(StatementReadSet.liveRowsForbidden());
        assertEquals(2, storage.scan().size());
    }

    @Test
    public void aStateTakenEarlierIsReadWhileRowsAsTheyStandAreNot() {
        final TableRowsState taken = storage.rowsState();
        engine.execute("INSERT INTO lrf VALUES (3, 'c')");
        engine.execute("UPDATE lrf SET v = 'z' WHERE k = 1");
        engine.execute("DELETE FROM lrf WHERE k = 2");
        final Object readSet = StatementReadSet.forbidLiveRows();
        final boolean reached;
        try {
            assertEquals(2, taken.size());
            assertEquals("[1, a]", String.valueOf(taken.row(0).getValues()));
            assertEquals("[2, b]", String.valueOf(taken.row(1).getValues()));
        } finally {
            reached = StatementReadSet.allowLiveRows(readSet);
        }
        assertFalse(reached, "a state taken earlier is no read of the rows as they stand");
        assertEquals(2, storage.scan().size());
    }

    @Test
    public void theThreadsOwnReadSetIsPutBack() {
        final Object first = StatementReadSet.forbidLiveRows();
        assertFalse(StatementReadSet.allowLiveRows(first));
        // No read set was kept before, and none is kept after: every table's write count stands.
        assertTrue(StatementReadSet.unchanged());
        assertEquals(2, storage.getRowCount());
    }
}
