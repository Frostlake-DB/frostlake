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
package dev.frostlake.executor;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.features.RefreshBesideEngine;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.PartitionRuns;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a refresh goes through one by one follows the rows that changed: the input rows it places, the runs it lays
 * the micro-partitions out in. And a table's query is parsed once, however often the table refreshes.
 */
public class DynamicTableRefreshPassesTest extends BaseDatabaseTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = pw REFRESH_MODE = INCREMENTAL AS ";
    private static final String QUERY = "SELECT row_id, k, v FROM raw"
        + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)";

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "counts what the engine does");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS pw");
        engine.execute("CREATE TABLE raw (row_id INT, k INT, v INT)");
        engine.execute("INSERT INTO raw SELECT SEQ4(), SEQ4() % 9000, 0 FROM TABLE(GENERATOR(ROWCOUNT => 20000))");
        engine.execute("CREATE DYNAMIC TABLE latest" + OPTIONS + QUERY);
        engine.execute("INSERT INTO raw VALUES (50000, 1, 1)");
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
    }

    private DynamicTable latest() {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable("LATEST");
    }

    /** Refreshes the table by the change of its input: how many input rows were placed one by one. */
    private long stepped() {
        final long before = DynamicTableDeltaRefresher.rowsStepped();
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        assertEquals("DELTA", latest().getLastRefreshPath());
        return DynamicTableDeltaRefresher.rowsStepped() - before;
    }

    @Test
    public void theRowsPlacedOneByOneAreTheRowsOfTheKeysTouched() {
        engine.execute("INSERT INTO raw VALUES (50001, 7, 1)");
        // The key's three rows and the one that came.
        assertEquals(4L, stepped());
        engine.execute("UPDATE raw SET v = 5 WHERE row_id = 18000");
        assertTrue(stepped() <= 4L);
        engine.execute("DELETE FROM raw WHERE k = 8000");
        assertTrue(stepped() <= 4L);
        assertEquals(engine.executeQuery(QUERY).getRows().toString(),
            engine.executeQuery("SELECT * FROM latest").getRows().toString());
        assertTrue(PartitionRuns.of(latest().getImagePartitions()).runs() <= 4);
    }

    @Test
    public void theRowsOfTheKeysTouchedAreNumberedInOnePass() {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        engine.execute("INSERT INTO raw VALUES (50001, 7, 1)");
        final long before = RowNumbers.rowsNumbered();
        assertEquals(4L, stepped());
        assertEquals(4L, RowNumbers.rowsNumbered() - before);
    }

    @Test
    public void theTablesQueryIsParsedOnce() {
        final long parsed = ChangeTrackedQuery.parsesMade();
        for (int i = 0; i < 3; i++) {
            engine.execute("INSERT INTO raw VALUES (" + (60000 + i) + ", 5, 1)");
            engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
            engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        }
        assertEquals(0L, ChangeTrackedQuery.parsesMade() - parsed);
        // Another definition is another text.
        engine.execute("CREATE DYNAMIC TABLE other" + OPTIONS + "SELECT row_id, v + 41 AS w FROM raw WHERE k = 5");
        assertEquals(1L, ChangeTrackedQuery.parsesMade() - parsed);
    }
}
