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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The chunks a table's scan describes are the rows as they stand when it scans, whatever was written since any
 * snapshot: a chunk no write touched keeps the statistics drawn from it, a chunk a write touched is another chunk
 * whose statistics are drawn again. The table here holds 3,072 rows in three chunks, written straight to its
 * storage, so no snapshot falls between a write and the scan after it.
 */
public class TableStorageScanBoundsTest extends BaseDatabaseTest {

    private static final int[] KEY = {1};

    private TableStorage storage;

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads the engine's own storage");
        engine.execute("CREATE TABLE t (id INT, k INT) CLUSTER BY (k)");
        storage = engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA.T");
        for (int i = 0; i < 3072; i++) {
            storage.insert(new Row(Long.valueOf(i), Long.valueOf(i / 1024 * 10)));
        }
    }

    private ScannedRows scan() {
        return (ScannedRows) storage.scanBounded(KEY);
    }

    private static String bounds(final ScannedRows rows) {
        final List<String> out = new ArrayList<String>();
        for (int chunk = 0; chunk < rows.chunks(); chunk++) {
            final ChunkBounds bounds = rows.bounds(chunk, 1);
            out.add(bounds == null ? "none" : bounds.least() + ".." + bounds.greatest());
        }
        return String.valueOf(out);
    }

    @Test
    public void aScanDescribesTheRowsAsTheyStand() {
        assertEquals("[0..0, 10..10, 20..20]", bounds(scan()));
        final ChunkBounds first = scan().bounds(0, 1);
        final ChunkBounds middle = scan().bounds(1, 1);
        final ChunkBounds last = scan().bounds(2, 1);
        assertSame(first, scan().bounds(0, 1), "a chunk nothing wrote keeps what was drawn from it");

        // A row rewritten in the second chunk: the other full chunks are the chunks they were.
        storage.update(1500, new Row(Long.valueOf(1500), Long.valueOf(77)));
        assertEquals("[0..0, 10..77, 20..20]", bounds(scan()));
        assertSame(first, scan().bounds(0, 1));
        assertSame(last, scan().bounds(2, 1));
        assertNotSame(middle, scan().bounds(1, 1));

        // A row appended: a fourth chunk of one row.
        storage.insert(new Row(Long.valueOf(9000), Long.valueOf(5)));
        assertEquals("[0..0, 10..77, 20..20, 5..5]", bounds(scan()));

        // Rows removed from the first chunk: every row behind them moves, every chunk is drawn anew.
        final List<Integer> gone = new ArrayList<Integer>();
        for (int i = 0; i < 1000; i++) {
            gone.add(Integer.valueOf(i));
        }
        storage.deleteAll(gone);
        assertEquals("[0..77, 10..20, 5..20]", bounds(scan()));
        assertEquals(2073, scan().size());

        storage.clear();
        assertEquals("[]", bounds(scan()));
        storage.insert(new Row(Long.valueOf(1), Long.valueOf(3)));
        assertEquals("[3..3]", bounds(scan()));
    }

    @Test
    public void theReadersListIsItsOwn() {
        final ScannedRows mine = scan();
        final ScannedRows other = scan();
        mine.remove(0);
        assertEquals(3071, mine.size());
        assertEquals(3072, other.size());
        assertEquals("[0..0, 10..10, 20..20]", bounds(other));
        assertEquals(3072, storage.getRowCount());
        // A row written after the scan is none of the list's.
        storage.insert(new Row(Long.valueOf(9000), Long.valueOf(99)));
        assertEquals(3072, other.size());
        assertEquals("[0..0, 10..10, 20..20]", bounds(other));
    }

    @Test
    public void aSnapshotTakenAfterAScanSharesItsChunksAndTheirStatistics() {
        final ChunkBounds first = scan().bounds(0, 1);
        engine.execute("INSERT INTO t VALUES (9000, 30)");
        final ScannedRows after = scan();
        assertEquals("[0..0, 10..10, 20..20, 30..30]", bounds(after));
        assertSame(first, after.bounds(0, 1));
        assertEquals(3073L, ((Number) engine.executeQuery("SELECT COUNT(*) FROM t AT(OFFSET => 0)").getRows().get(0)
            .getValue(0)).longValue());
    }
}
