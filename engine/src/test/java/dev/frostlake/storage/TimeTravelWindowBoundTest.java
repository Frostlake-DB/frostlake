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

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table's time-travel window is bounded by the rows its snapshots copied as well as by their count: statements
 * that replace every row drop the oldest points once the copies pass the bound, the last two snapshots always kept,
 * while appends, which copy only the last chunk, keep the window whole. A deletion leaves the rows before the first
 * deleted one shared with the snapshot before it.
 */
public class TimeTravelWindowBoundTest extends BaseDatabaseTest {

    private TableStorage storage(final String table) {
        return engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA." + table);
    }

    private Object cell(final String sql) {
        return engine.execute(sql).getResultSets().get(0).getRows().get(0).getValues().get(0);
    }

    private String lastQuery() {
        return String.valueOf(cell("SELECT LAST_QUERY_ID(-1)"));
    }

    @Test
    public void rewritesDropTheOldestPointsOnceTheirCopiesPassTheBound() {
        engine.getStorageEngine().setMaxRetainedRows(350);
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 100))");
        engine.execute("UPDATE t SET n = 1");
        final String first = lastQuery();
        for (int i = 2; i <= 6; i++) {
            engine.execute("UPDATE t SET n = " + i);
        }
        final String last = lastQuery();
        final TableStorage storage = storage("T");
        assertTrue(storage.isHistoryEvicted());
        assertEquals(3, storage.getSnapshots().size());
        assertEquals(5L, ((Number) cell("SELECT MAX(n) FROM t BEFORE (STATEMENT => '" + last + "')")).longValue());
        assertEquals("Time travel data is not available for table T. The requested time is either beyond the allowed time travel period or before the object creation time.", assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                cell("SELECT MAX(n) FROM t BEFORE (STATEMENT => '" + first + "')");
            }
        }).getMessage());
    }

    @Test
    public void theLastTwoSnapshotsStayWhateverTheyHold() {
        engine.getStorageEngine().setMaxRetainedRows(10);
        engine.execute("CREATE TABLE t (id INT, n INT)");
        engine.execute("INSERT INTO t SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 100))");
        engine.execute("UPDATE t SET n = 1");
        engine.execute("UPDATE t SET n = 2");
        final String last = lastQuery();
        assertEquals(2, storage("T").getSnapshots().size());
        assertEquals(1L, ((Number) cell("SELECT MAX(n) FROM t BEFORE (STATEMENT => '" + last + "')")).longValue());
    }

    @Test
    public void appendsKeepTheWindowWhole() {
        engine.getStorageEngine().setMaxRetainedRows(3 * ChunkedList.CHUNK);
        engine.execute("CREATE TABLE t (id INT)");
        engine.execute("INSERT INTO t SELECT SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
        for (int i = 0; i < 20; i++) {
            engine.execute("INSERT INTO t VALUES (" + i + ")");
        }
        final TableStorage storage = storage("T");
        assertTrue(storage.getSnapshots().size() >= 2);
        final List<TableSnapshot> snapshots = storage.getSnapshots();
        final ChunkedList<?> newest = (ChunkedList<?>) snapshots.get(snapshots.size() - 1).rows;
        assertTrue(newest.copied() <= ChunkedList.CHUNK, "copied " + newest.copied());
    }

    @Test
    public void aDeletionSharesTheRowsBeforeTheFirstDeletedOne() {
        engine.execute("CREATE TABLE t (id INT)");
        engine.execute("INSERT INTO t SELECT SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
        engine.execute("DELETE FROM t WHERE id >= 4990 OR id = 4500");
        final TableStorage storage = storage("T");
        final List<TableSnapshot> snapshots = storage.getSnapshots();
        final ChunkedList<?> newest = (ChunkedList<?>) snapshots.get(snapshots.size() - 1).rows;
        assertEquals(4989, newest.size());
        assertTrue(newest.copied() < 5000 - 4 * ChunkedList.CHUNK + 1, "copied " + newest.copied());
        assertFalse(storage.isHistoryEvicted());
        assertEquals(4989L, ((Number) cell("SELECT COUNT(*) FROM t")).longValue());
        assertEquals(0L, ((Number) cell("SELECT COUNT(*) FROM t WHERE id = 4500 OR id >= 4990")).longValue());
    }
}
