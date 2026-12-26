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

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A dynamic table holds each of its rows once. The rows its next refresh is compared with are the rows of its last
 * refresh themselves wherever a row is compared by its own values, and a list of their own only where comparing
 * reads a value another way - a whole number of a small class, a decimal with zeros at its end. The rows one
 * statement loads hold one timestamp between them where each reads the statement's clock.
 */
public class DynamicTableHoldsARowOnceTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(), "what a dynamic table holds is the engine's own");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS once_wh");
        engine.execute("""
            CREATE OR REPLACE TABLE raw (row_id NUMBER, site_id VARCHAR, reading_id VARCHAR, action VARCHAR,
                src OBJECT, row_created_at TIMESTAMP)
            """);
        load(0, 40);
        engine.execute("""
            CREATE OR REPLACE DYNAMIC TABLE readings TARGET_LAG = '1 day' WAREHOUSE = once_wh
                REFRESH_MODE = INCREMENTAL CLUSTER BY (site_id) AS
            SELECT row_id, site_id, reading_id, action = 'DELETE' AS is_deleted,
                   src:reading:state::VARCHAR AS state,
                   src:reading:seen::TIMESTAMP_NTZ AS last_observed_at,
                   CASE src:reading:severity::VARCHAR WHEN 'HIGH' THEN 3 WHEN 'LOW' THEN 1 END AS risk_level,
                   src:reading::OBJECT AS attributes, row_created_at AS row_updated_at
            FROM raw
            QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY site_id, reading_id ORDER BY row_id DESC)
            """);
        engine.execute("""
            CREATE OR REPLACE DYNAMIC TABLE reading_index TARGET_LAG = '1 day' WAREHOUSE = once_wh
                REFRESH_MODE = INCREMENTAL AS
            SELECT site_id, reading_id FROM readings
            """);
    }

    @Override
    protected void teardownTest() {
        engine.execute("DROP WAREHOUSE IF EXISTS once_wh");
    }

    /** Loads the readings numbered from one number up to another, each as the newest version of its reading. */
    private void load(final int from, final int to) {
        engine.execute("""
            INSERT INTO raw
            SELECT %d + SEQ4() + 1000 * (SELECT COUNT(*) FROM raw), 'site-' || MOD(%d + SEQ4(), 3),
                   'reading-' || (%d + SEQ4()), 'UPSERT',
                   OBJECT_CONSTRUCT('reading', OBJECT_CONSTRUCT('state', 'ACTIVE', 'seen', '2026-06-01T00:00:03Z',
                       'severity', IFF(MOD(SEQ4(), 2) = 0, 'HIGH', 'LOW'), 'origin',
                       OBJECT_CONSTRUCT('vendor', 'a vendor of probes'))),
                   CURRENT_TIMESTAMP()
            FROM TABLE(GENERATOR(ROWCOUNT => %d))
            """.formatted(from, from, from, to - from));
    }

    private DynamicTable table(final String name) {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA").getDynamicTable(name);
    }

    /** How many of a table's rows are compared as a list of their own, apart from the row its refresh holds. */
    private int rowsComparedApart(final String name) {
        final DynamicTable table = table(name);
        final DynamicTableRefresh last = table.lastRefresh();
        final List<List<Object>> image = table.getRefreshImage();
        assertEquals(last.size(), image.size());
        int apart = 0;
        for (int row = 0; row < image.size(); row++) {
            assertEquals(last.rowAt(row).size(), image.get(row).size());
            if (image.get(row) != last.rowAt(row)) {
                apart++;
            }
        }
        return apart;
    }

    @Test
    public void theRowsARefreshIsComparedWithAreTheRowsItHolds() {
        assertEquals(40, table("READINGS").lastRefresh().size());
        assertEquals(0, rowsComparedApart("READINGS"));
        assertEquals(0, rowsComparedApart("READING_INDEX"));
    }

    @Test
    public void aRefreshByTheChangeOfItsInputHoldsTheRowsThatComeOnceToo() {
        load(30, 50);
        engine.execute("ALTER DYNAMIC TABLE readings REFRESH");
        assertEquals("DELTA", table("READINGS").getLastRefreshPath());
        engine.execute("ALTER DYNAMIC TABLE reading_index REFRESH");
        assertEquals("DELTA", table("READING_INDEX").getLastRefreshPath());
        assertEquals(50, table("READINGS").lastRefresh().size());
        assertEquals(50, table("READING_INDEX").lastRefresh().size());
        assertEquals(0, rowsComparedApart("READINGS"));
        assertEquals(0, rowsComparedApart("READING_INDEX"));
        assertEquals("50|50|20", answer("""
            SELECT COUNT(*), COUNT(DISTINCT reading_id), COUNT_IF(row_id >= 1000) FROM readings
            """));
        load(0, 5);
        engine.execute("DELETE FROM raw WHERE reading_id = 'reading-49'");
        engine.execute("ALTER DYNAMIC TABLE readings REFRESH");
        engine.execute("ALTER DYNAMIC TABLE reading_index REFRESH");
        assertEquals(0, rowsComparedApart("READINGS"));
        assertEquals(0, rowsComparedApart("READING_INDEX"));
        assertEquals("49|49", answer("SELECT COUNT(*), COUNT(DISTINCT reading_id) FROM reading_index"));
    }

    @Test
    public void aRowComparedAnotherWayThanItReadsKeepsAListToBeComparedBy() {
        engine.execute("CREATE OR REPLACE TABLE prices (id NUMBER, price NUMBER(10, 2), ratio FLOAT)");
        engine.execute("INSERT INTO prices VALUES (1, 2.50, 1.0), (2, 3.25, 0.5), (3, 4.00, 2.0)");
        engine.execute("""
            CREATE OR REPLACE DYNAMIC TABLE priced TARGET_LAG = '1 day' WAREHOUSE = once_wh AS
            SELECT id, price, ratio FROM prices
            """);
        assertEquals(3, rowsComparedApart("PRICED"));
        engine.execute("INSERT INTO prices VALUES (4, 5.10, 3.5)");
        engine.execute("ALTER DYNAMIC TABLE priced REFRESH");
        assertEquals(4, rowsComparedApart("PRICED"));
        assertEquals("1|2.50|1.0 ;; 2|3.25|0.5 ;; 3|4.00|2.0 ;; 4|5.10|3.5", answer(
            "SELECT id, price, ratio FROM priced ORDER BY id"));
        engine.execute("ALTER DYNAMIC TABLE priced REFRESH");
        assertEquals(4, rowsComparedApart("PRICED"));
    }

    @Test
    public void theRowsOneStatementLoadsHoldOneTimestampBetweenThem() {
        final List<Row> rows = engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA.RAW").scan();
        assertEquals(40, rows.size());
        for (int row = 1; row < rows.size(); row++) {
            assertSame(rows.get(0).getValue(5), rows.get(row).getValue(5), "row " + row);
        }
        load(40, 45);
        final List<Row> after = engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA.RAW").scan();
        assertSame(after.get(40).getValue(5), after.get(44).getValue(5));
        assertNotSame(after.get(0).getValue(5), after.get(40).getValue(5));
        assertTrue(answer("SELECT COUNT(DISTINCT row_created_at) FROM raw").equals("2"));
        final DynamicTable readings = table("READINGS");
        for (int row = 1; row < readings.lastRefresh().size(); row++) {
            assertSame(readings.lastRefresh().rowAt(0).get(8), readings.lastRefresh().rowAt(row).get(8));
        }
    }

    @Test
    public void rowsThatEachReadAnEqualTimestampHoldOneBetweenThem() {
        // Each row's document names the moment it was seen, and each row is given the moment of its batch as a
        // text of its own: the rows kept hold one timestamp for each moment.
        final DynamicTable readings = table("READINGS");
        for (int row = 1; row < readings.lastRefresh().size(); row++) {
            assertSame(readings.lastRefresh().rowAt(0).get(5), readings.lastRefresh().rowAt(row).get(5), "row " + row);
        }
        engine.execute("CREATE OR REPLACE TABLE stamped (id NUMBER, at TIMESTAMP_NTZ)");
        engine.execute("""
            INSERT INTO stamped
            SELECT SEQ4(), ('2026-06-01 00:00:0' || MOD(SEQ4(), 2) || '.250')::TIMESTAMP_NTZ
            FROM TABLE(GENERATOR(ROWCOUNT => 20))
            """);
        final List<Row> rows = engine.getStorageEngine().getTableStorage("TEST_DB.TEST_SCHEMA.STAMPED").scan();
        for (int row = 2; row < rows.size(); row++) {
            assertSame(rows.get(row - 2).getValue(1), rows.get(row).getValue(1), "row " + row);
        }
        assertNotSame(rows.get(0).getValue(1), rows.get(1).getValue(1));
        assertEquals("2026-06-01T00:00:00.250|2026-06-01T00:00:01.250|2", answer(
            "SELECT MIN(at), MAX(at), COUNT(DISTINCT at) FROM stamped"));
    }
}
