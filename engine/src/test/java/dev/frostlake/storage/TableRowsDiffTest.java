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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two states of a table's rows tell which rows a write added, removed or rewrote: by each row's identity and by the
 * row itself, walked from the first position the two states do not share.
 */
public class TableRowsDiffTest extends BaseDatabaseTest {

    private static final int ROWS = 5000;

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine's storage holds");
        engine.execute("CREATE TABLE t (id INT, v INT)");
        engine.execute("INSERT INTO t SELECT SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
    }

    private TableStorage storage() {
        return engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA.T");
    }

    /** The values of column {@code id} at some positions of a state. */
    private static List<Long> idsAt(final TableRowsState state, final int[] positions) {
        final List<Long> ids = new ArrayList<>();
        for (final int position : positions) {
            ids.add(Long.valueOf(((Number) state.row(position).getValue(0)).longValue()));
        }
        return ids;
    }

    @Test
    public void aStateTakenTwiceWithNoWriteBetweenIsOneState() {
        final TableRowsState first = storage().rowsState();
        final TableRowsState second = storage().rowsState();
        assertSame(first.rows(), second.rows(), "no row was written: the lists are the lists taken before");
        assertTrue(TableRowsDiff.between(first, second).isEmpty());
        assertTrue(first.idsRise());
        assertEquals(ROWS, first.size());
        assertEquals(ROWS, first.leadingSharedWith(second) + ROWS % ChunkedList.CHUNK);
    }

    @Test
    public void rowsAppendedAreComparedOverTheLastChunkAlone() {
        final TableRowsState before = storage().rowsState();
        engine.execute("INSERT INTO t VALUES (9001, 1), (9002, 2)");
        final TableRowsState now = storage().rowsState();
        final TableRowsDiff diff = TableRowsDiff.between(before, now);
        assertEquals(0, diff.removed().length);
        assertEquals(Arrays.asList(Long.valueOf(9001), Long.valueOf(9002)), idsAt(now, diff.added()));
        assertEquals(Arrays.toString(new int[] {ROWS, ROWS + 1}), Arrays.toString(diff.added()));
        // Every full chunk of the earlier state is the later state's own.
        assertEquals(ROWS / ChunkedList.CHUNK * ChunkedList.CHUNK, now.leadingSharedWith(before));
        assertSame(before.row(0), now.row(0));
    }

    @Test
    public void aRowRewrittenInPlaceIsGoneAndNewAtItsPlace() {
        final TableRowsState before = storage().rowsState();
        engine.execute("UPDATE t SET v = 7 WHERE id = 2500");
        final TableRowsState now = storage().rowsState();
        final TableRowsDiff diff = TableRowsDiff.between(before, now);
        assertEquals(Arrays.asList(Long.valueOf(2500)), idsAt(before, diff.removed()));
        assertEquals(Arrays.asList(Long.valueOf(2500)), idsAt(now, diff.added()));
        assertEquals(before.id(diff.removed()[0]), now.id(diff.added()[0]), "the row keeps its identity");
        assertNotSame(before.row(diff.removed()[0]), now.row(diff.added()[0]));
        assertEquals(diff.added()[0], now.positionOf(now.id(diff.added()[0])));
    }

    @Test
    public void rowsRewrittenInPlaceAreComparedOverTheirOwnChunks() {
        engine.execute("INSERT INTO t SELECT 100000 + SEQ4(), 0 FROM TABLE(GENERATOR(ROWCOUNT => 15480))");
        final TableRowsState before = storage().rowsState();
        engine.execute("UPDATE t SET v = 7 WHERE id IN (1, 2500)");
        final TableRowsState now = storage().rowsState();
        final long walked = TableRowsDiff.rowsWalked();
        final TableRowsDiff diff = TableRowsDiff.between(before, now);
        assertEquals(2L * ChunkedList.CHUNK, TableRowsDiff.rowsWalked() - walked, "the two chunks, of twenty");
        assertEquals("[1, 2500]", Arrays.toString(diff.removed()));
        assertEquals("[1, 2500]", Arrays.toString(diff.added()));
    }

    @Test
    public void rowsRemovedFromTheMiddleLeaveTheOthersInOrder() {
        final TableRowsState before = storage().rowsState();
        engine.execute("DELETE FROM t WHERE id IN (3, 1024, 4999)");
        engine.execute("INSERT INTO t VALUES (9001, 1)");
        final TableRowsState now = storage().rowsState();
        final TableRowsDiff diff = TableRowsDiff.between(before, now);
        assertEquals(Arrays.asList(Long.valueOf(3), Long.valueOf(1024), Long.valueOf(4999)),
            idsAt(before, diff.removed()));
        assertEquals(Arrays.asList(Long.valueOf(9001)), idsAt(now, diff.added()));
        assertEquals(ROWS - 2, now.size());
        assertTrue(now.idsRise());
        assertEquals(-1, now.positionOf(before.id(3)));
    }

    @Test
    public void aTableEmptiedAndLoadedAgainHoldsNoRowItHeld() {
        final TableRowsState before = storage().rowsState();
        engine.execute("TRUNCATE TABLE t");
        engine.execute("INSERT INTO t VALUES (1, 1), (2, 2)");
        final TableRowsState now = storage().rowsState();
        final TableRowsDiff diff = TableRowsDiff.between(before, now);
        assertEquals(ROWS, diff.removed().length);
        assertEquals(2, diff.added().length);
    }

    @Test
    public void severalWritesBetweenTwoStatesAreOneChange() {
        final TableRowsState before = storage().rowsState();
        engine.execute("INSERT INTO t VALUES (9001, 1)");
        engine.execute("UPDATE t SET v = 3 WHERE id = 9001");
        engine.execute("DELETE FROM t WHERE id = 10");
        engine.execute("INSERT INTO t VALUES (9002, 1)");
        engine.execute("DELETE FROM t WHERE id = 9002");
        final TableRowsState now = storage().rowsState();
        final TableRowsDiff diff = TableRowsDiff.between(before, now);
        assertEquals(Arrays.asList(Long.valueOf(10)), idsAt(before, diff.removed()));
        assertEquals(Arrays.asList(Long.valueOf(9001)), idsAt(now, diff.added()));
        assertEquals(Long.valueOf(3), Long.valueOf(((Number) now.row(diff.added()[0]).getValue(1)).longValue()));
    }
}
