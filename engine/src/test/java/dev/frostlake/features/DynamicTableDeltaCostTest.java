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
package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.stream.StreamManager;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * What a refresh by change reads follows the change, not the table: the input rows it hands to the table's query,
 * the keys it computes again, and the rows it reads once to tell which input row answered which row of the table.
 * The input here holds 10,000 rows, ten for each of 1,000 keys.
 */
public class DynamicTableDeltaCostTest extends BaseDatabaseTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = cw REFRESH_MODE = INCREMENTAL AS ";
    private static final int ROWS = 10_000;

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "reads what the engine keeps of its own");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS cw");
        engine.execute("CREATE TABLE raw (row_id INT, k INT, v INT, items ARRAY)");
        engine.execute("INSERT INTO raw SELECT SEQ4(), SEQ4() % 1000, SEQ4() % 7, ARRAY_CONSTRUCT(SEQ4(), 1)"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
    }

    private DynamicTable table(final String name) {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable(name);
    }

    /** Refreshes a table and answers the way its refresh took with what it read: rows read, rows mapped, keys. */
    private String refreshed(final String name) {
        engine.execute("ALTER DYNAMIC TABLE " + name + " REFRESH");
        final DynamicTable table = table(name.toUpperCase(Locale.ROOT));
        return table.getLastRefreshPath() + " read=" + table.getLastRefreshRowsRead() + " mapped="
            + table.getLastRefreshRowsMapped() + " keys=" + table.getLastRefreshKeys();
    }

    private void assertHoldsItsQuery(final String name, final String query) {
        assertEquals("0|0", engine.executeQuery("SELECT (SELECT COUNT(*) FROM (SELECT * FROM " + name + " EXCEPT "
            + query + ")) || '|' || (SELECT COUNT(*) FROM (" + query + " EXCEPT SELECT * FROM " + name + "))")
            .getRows().get(0).getValue(0));
        assertEquals(engine.executeQuery("SELECT COUNT(*) FROM (" + query + ")").getRows().get(0).getValue(0),
            engine.executeQuery("SELECT COUNT(*) FROM " + name).getRows().get(0).getValue(0));
    }

    @Test
    public void aRowWrittenToOneKeyReadsTheRowsOfThatKey() {
        final String query = "SELECT row_id, k, v FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)";
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + query);
        final long read = table("LATEST").getQueryReads();
        // The first refresh by change reads the input once, the keys' columns and the window's alone, to tell
        // which of its rows answered each row of the table; the query's items are computed for the key's rows.
        engine.execute("INSERT INTO raw SELECT 20000, 7, 1, ARRAY_CONSTRUCT(1)");
        assertEquals("DELTA read=11 mapped=" + ROWS + " keys=1", refreshed("latest"));
        assertHoldsItsQuery("latest", query);
        // From then on nothing is read but the rows of the keys written.
        final DynamicTableRefresh before = table("LATEST").lastRefresh();
        engine.execute("INSERT INTO raw SELECT 20001, 8, 1, ARRAY_CONSTRUCT(1)");
        assertEquals("DELTA read=11 mapped=0 keys=1", refreshed("latest"));
        assertSame(before.rowAt(0), table("LATEST").lastRefresh().rowAt(0), "a row of another key is kept, not read");
        engine.execute("UPDATE raw SET v = 6 WHERE row_id = 55");
        assertEquals("DELTA read=10 mapped=0 keys=1", refreshed("latest"));
        // The row a key kept goes: the key's other rows are read for the next.
        engine.execute("DELETE FROM raw WHERE row_id = 9123");
        assertEquals("DELTA read=9 mapped=0 keys=1", refreshed("latest"));
        // A row moves from one key to another: both are read.
        engine.execute("UPDATE raw SET k = 200 WHERE row_id = 100");
        assertEquals("DELTA read=20 mapped=0 keys=2", refreshed("latest"));
        engine.execute("INSERT INTO raw SELECT 30000 + SEQ4(), 500 + SEQ4() % 3, 0, ARRAY_CONSTRUCT(2)"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 6))");
        assertEquals("DELTA read=36 mapped=0 keys=3", refreshed("latest"));
        assertEquals("UNCHANGED read=0 mapped=0 keys=0", refreshed("latest"));
        assertHoldsItsQuery("latest", query);
        assertEquals(read + 6, table("LATEST").getQueryReads(), "each refresh by change read the query once");
    }

    @Test
    public void aRefreshThatFindsNothingNewComparesNoRow() {
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT row_id, k, v FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)");
        engine.execute("CREATE DYNAMIC TABLE kept" + OPTIONS + "SELECT row_id, v FROM raw WHERE v > 0");
        engine.execute("CREATE STREAM of_kept ON DYNAMIC TABLE kept");
        refreshed("latest");
        refreshed("kept");
        final long compared = DynamicTableRefresh.rowsCompared();
        final long tracked = StreamManager.refreshRowsCompared();
        final int refreshes = table("KEPT").getRefreshes().size();
        assertEquals("UNCHANGED read=0 mapped=0 keys=0", refreshed("latest"));
        assertEquals("UNCHANGED read=0 mapped=0 keys=0", refreshed("kept"));
        assertEquals(0L, DynamicTableRefresh.rowsCompared() - compared);
        assertEquals(0L, StreamManager.refreshRowsCompared() - tracked);
        assertEquals(refreshes + 1, table("KEPT").getRefreshes().size(), "the refresh is kept for time travel");
        // The stream follows the next change as before.
        engine.execute("INSERT INTO raw VALUES (20000, 1, 2, NULL)");
        assertEquals("DELTA read=1 mapped=" + ROWS + " keys=0", refreshed("kept"));
        assertEquals("20000|INSERT", engine.executeQuery("SELECT row_id || '|' || METADATA$ACTION FROM of_kept")
            .getRows().get(0).getValue(0));
    }

    @Test
    public void rowsWrittenToATableReadThoseRows() {
        final String query = "SELECT row_id, v * 2 AS twice FROM raw WHERE v % 2 = 0";
        engine.execute("CREATE DYNAMIC TABLE kept" + OPTIONS + query);
        engine.execute("INSERT INTO raw VALUES (20000, 1, 2, NULL), (20001, 1, 3, NULL), (20002, 1, 4, NULL)");
        assertEquals("DELTA read=3 mapped=" + ROWS + " keys=0", refreshed("kept"));
        engine.execute("INSERT INTO raw VALUES (20003, 1, 2, NULL)");
        assertEquals("DELTA read=1 mapped=0 keys=0", refreshed("kept"));
        // Rows that go are not read at all; a row rewritten is read as it is now.
        engine.execute("DELETE FROM raw WHERE row_id < 5");
        assertEquals("DELTA read=0 mapped=0 keys=0", refreshed("kept"));
        engine.execute("UPDATE raw SET v = v + 1 WHERE row_id IN (10, 11)");
        assertEquals("DELTA read=2 mapped=0 keys=0", refreshed("kept"));
        assertHoldsItsQuery("kept", query);
    }

    @Test
    public void aTableReadWholeMapsItsRowsByCountingThem() {
        final String query = "SELECT row_id, k FROM raw";
        engine.execute("CREATE DYNAMIC TABLE plain" + OPTIONS + query);
        // Every input row answers one row: no query is asked for the places.
        engine.execute("INSERT INTO raw VALUES (20000, 1, 2, NULL)");
        assertEquals("DELTA read=1 mapped=0 keys=0", refreshed("plain"));
        engine.execute("DELETE FROM raw WHERE row_id = 17");
        assertEquals("DELTA read=0 mapped=0 keys=0", refreshed("plain"));
        assertHoldsItsQuery("plain", query);
    }

    @Test
    public void aTableBehindATableReadsTheRowsThatChangedThere() {
        final String latest = "SELECT row_id, k, items FROM raw"
            + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)";
        final String narrow = "SELECT k, row_id FROM latest";
        final String flat = "SELECT l.k, e.value::INT AS item FROM latest l, LATERAL FLATTEN(input => l.items) e";
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + latest);
        engine.execute("CREATE DYNAMIC TABLE narrow" + OPTIONS + narrow);
        engine.execute("CREATE DYNAMIC TABLE flat" + OPTIONS + flat);
        engine.execute("INSERT INTO raw SELECT 20000, 7, 1, ARRAY_CONSTRUCT(1, 2, 3)");
        // One key's row changed in the table before them: that one row is read.
        assertEquals("DELTA read=1 mapped=0 keys=0", refreshed("narrow"));
        assertEquals("DELTA read=1 mapped=1000 keys=0", refreshed("flat"));
        engine.execute("INSERT INTO raw SELECT 20001, 8, 1, ARRAY_CONSTRUCT(4) UNION ALL SELECT 20002, 9, 1,"
            + " ARRAY_CONSTRUCT()");
        assertEquals("DELTA read=2 mapped=0 keys=0", refreshed("narrow"));
        assertEquals("DELTA read=2 mapped=0 keys=0", refreshed("flat"));
        // A whole key goes from the input: its row goes from each table, and nothing is read.
        engine.execute("DELETE FROM raw WHERE k = 5");
        assertEquals("DELTA read=0 mapped=0 keys=0", refreshed("narrow"));
        assertEquals("DELTA read=0 mapped=0 keys=0", refreshed("flat"));
        assertHoldsItsQuery("latest", latest);
        assertHoldsItsQuery("narrow", narrow);
        assertHoldsItsQuery("flat", flat);
        assertEquals(999L, ((Number) engine.executeQuery("SELECT COUNT(*) FROM narrow").getRows().get(0).getValue(0))
            .longValue());
    }
}
