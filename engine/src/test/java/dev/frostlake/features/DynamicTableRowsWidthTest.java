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
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsCopiedOnRead;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * What a read of a dynamic table touches of the rows its filter skips: how wide the refresh's rows are is read
 * from them once for a refresh's list of rows, not once for every read, and a row that is read is the reader's
 * own row of the stored values.
 */
public class DynamicTableRowsWidthTest extends BaseDatabaseTest {

    private static final int ROWS = 10_240;

    @BeforeEach
    public void createTable() {
        engine.execute("CREATE TABLE t (id INT, k INT, v INT)");
        engine.execute("INSERT INTO t SELECT SEQ4(), FLOOR(SEQ4() / 1024), SEQ4() % 7"
            + " FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH CLUSTER BY (k)"
            + " AS SELECT id, k, v FROM t");
    }

    private DynamicTable table() {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable("DT");
    }

    /** Runs a query; answers its rows, the rows copied for it and how often a refresh's rows were measured. */
    private String cost(final String sql) {
        final long copied = RowsCopiedOnRead.rowsCopied();
        final long measured = DynamicTableRefresh.widthsRead();
        final int answered = engine.executeQuery(sql).getRows().size();
        return answered + " copied=" + (RowsCopiedOnRead.rowsCopied() - copied) + " measured="
            + (DynamicTableRefresh.widthsRead() - measured);
    }

    @Test
    public void theRowsOfARefreshAreMeasuredOnceHoweverManyReadsFilterOnTheKey() {
        assertEquals("1024 copied=1033 measured=1", cost("SELECT * FROM dt WHERE k = 3"));
        assertEquals("1024 copied=1033 measured=0", cost("SELECT * FROM dt WHERE k = 4"));
        assertEquals("146 copied=1033 measured=0",
            cost("WITH c AS (SELECT * FROM dt WHERE k = 5) SELECT id FROM c WHERE v = 1"));
        assertEquals("0 copied=10 measured=0", cost("SELECT * FROM dt WHERE k = 77"));
        // A refresh that finds nothing new keeps the list of rows, and what is known of it.
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        assertEquals("1024 copied=1033 measured=0", cost("SELECT * FROM dt WHERE k = 3"));
        // A refresh that changes rows keeps a new list, which is measured when it is first read so.
        engine.execute("INSERT INTO t VALUES (99999, 3, 1)");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
        final long measured = DynamicTableRefresh.widthsRead();
        assertEquals(1025, engine.executeQuery("SELECT * FROM dt WHERE k = 3").getRows().size());
        assertEquals(1L, DynamicTableRefresh.widthsRead() - measured);
        assertEquals(1024, engine.executeQuery("SELECT * FROM dt WHERE k = 4").getRows().size());
        assertEquals(1L, DynamicTableRefresh.widthsRead() - measured);
        assertEquals(3, table().lastRefresh().rowsWidth());
    }

    @Test
    public void rowsOfAnotherWidthThanTheQueryAnswersAreNotRead() {
        final List<List<Object>> narrow = new ArrayList<List<Object>>();
        final List<List<Object>> mixed = new ArrayList<List<Object>>();
        for (int i = 0; i < 40; i++) {
            narrow.add(new ArrayList<Object>(Arrays.<Object>asList(Long.valueOf(i), Long.valueOf(1))));
            mixed.add(new ArrayList<Object>(i == 39 ? Arrays.<Object>asList(Long.valueOf(i))
                : Arrays.<Object>asList(Long.valueOf(i), Long.valueOf(1), Long.valueOf(2))));
        }
        assertEquals(2, DynamicTableRefresh.keeping(1L, 1L, narrow, null).rowsWidth());
        assertEquals(-1, DynamicTableRefresh.keeping(2L, 2L, mixed, null).rowsWidth());
        assertEquals(-1, DynamicTableRefresh.keeping(3L, 3L, new ArrayList<List<Object>>(), null).rowsWidth());
        // The table's query answers three columns; a refresh of rows two wide is no answer of it, and the query
        // is run in its place, on or off the key.
        table().keepRefresh(DynamicTableRefresh.keeping(Long.MAX_VALUE - 1, System.currentTimeMillis(), narrow,
            null));
        assertEquals("1024 copied=0 measured=1", cost("SELECT * FROM dt WHERE k = 3"));
        assertEquals("1024 copied=0 measured=0", cost("SELECT * FROM dt WHERE k = 3"));
        assertEquals(ROWS, engine.executeQuery("SELECT * FROM dt").getRows().size());
    }

    @Test
    public void aRowReadIsTheReadersOwnRowOfTheStoredValues() {
        final DynamicTableRefresh last = table().lastRefresh();
        final List<Object> stored = last.rowAt(5);
        final Object[] held = stored.toArray();
        final Row first = engine.executeQuery("SELECT * FROM dt WHERE k = 0 AND id = 5").getRows().get(0);
        final Row whole = engine.executeQuery("SELECT * FROM dt").getRows().get(5);
        assertEquals(stored, first.getValues());
        assertEquals(stored, whole.getValues());
        assertNotSame(first, whole);
        // A reader that writes its row writes neither the stored row nor another reader's.
        first.setValue(2, "written");
        whole.getValues().set(1, "written");
        assertEquals(Arrays.asList(held), last.rowAt(5));
        assertSame(stored, table().lastRefresh().rowAt(5));
        assertEquals(Arrays.asList(held),
            engine.executeQuery("SELECT * FROM dt WHERE k = 0 AND id = 5").getRows().get(0).getValues());
        assertEquals(Arrays.asList(held), engine.executeQuery("SELECT * FROM dt").getRows().get(5).getValues());
    }
}
