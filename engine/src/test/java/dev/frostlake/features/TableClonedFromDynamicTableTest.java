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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * CREATE TABLE ... CLONE of a dynamic table makes a plain table of the rows its last refresh left, whatever its query
 * answers now; a dynamic table is not cloned from a table.
 */
public class TableClonedFromDynamicTableTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (id INT, s VARCHAR(10))");
        engine.execute("INSERT INTO t VALUES (1, 'a'), (2, 'b')");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS clone_wh");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 day' WAREHOUSE = clone_wh AS SELECT id, s FROM "
            + "t");
        engine.execute("INSERT INTO t VALUES (3, 'c')");
    }

    @Test
    public void thePlainTableHoldsTheLastRefresh() {
        assertCells(new String[][] {
            {"CREATE TABLE tc CLONE dt",
                "Table TC successfully created."},
            {"SELECT * FROM tc ORDER BY 1",
                "1|a ;; 2|b"},
            {"INSERT INTO tc VALUES (9, 'z')",
                "1", ENGINE_ONLY},
            {"SELECT COUNT(*) FROM tc",
                "3", ENGINE_ONLY},
            {"SELECT COUNT(*) FROM dt",
                "2", ENGINE_ONLY},
            {"CREATE DYNAMIC TABLE d4 CLONE t",
                "REFUSED SQL compilation error: | Invalid operation Cannot clone a dynamic table from a table."},
        });
    }

    @Test
    public void everyFormOfTheStatementClonesOne() {
        assertCells(new String[][] {
            {"CREATE TABLE tc CLONE dt",
                "Table TC successfully created.", ENGINE_ONLY},
            {"CREATE TABLE tc CLONE dt",
                "REFUSED SQL compilation error: | Object 'TC' already exists.", ENGINE_ONLY},
            {"CREATE TABLE IF NOT EXISTS tc CLONE dt",
                "TC already exists, statement succeeded.", ENGINE_ONLY},
            {"CREATE OR REPLACE TABLE tc CLONE test_schema.dt",
                "Table TC successfully created.", ENGINE_ONLY},
            {"CREATE TEMPORARY TABLE tt CLONE test_db.test_schema.dt",
                "Table TT successfully created.", ENGINE_ONLY},
            {"SELECT COUNT(*) FROM tt",
                "2", ENGINE_ONLY},
            {"CREATE TABLE ta CLONE dt AT (OFFSET => 0)",
                "Table TA successfully created.", ENGINE_ONLY},
            {"SELECT COUNT(*) FROM ta",
                "2", ENGINE_ONLY},
            {"CREATE TABLE tb CLONE dt AT (OFFSET => -86400)",
                "REFUSED Time travel data is not available for table DT. The requested time is "
                + "either beyond the allowed time travel period or before the object creation time.", ENGINE_ONLY},
            {"CREATE TABLE tn CLONE nosuch",
                "REFUSED SQL compilation error: | Object 'NOSUCH' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on TABLE "
                + "NOSUCH.", ENGINE_ONLY},
        });
    }

    @Test
    public void aSourceWithNoRowsYetAndATransientOneAreRefused() {
        assertCells(new String[][] {
            {"CREATE DYNAMIC TABLE d2 TARGET_LAG = '1 day' WAREHOUSE = clone_wh INITIALIZE = ON_SCHEDULE AS "
                + "SELECT id FROM t",
                "Dynamic table D2 successfully created.", ENGINE_ONLY},
            {"CREATE TABLE t2 CLONE d2",
                "REFUSED Dynamic Table 'TEST_DB.TEST_SCHEMA.D2' is not initialized. Please run "
                + "a manual refresh or wait for a scheduled refresh before querying.", ENGINE_ONLY},
            {"CREATE TRANSIENT DYNAMIC TABLE d3 TARGET_LAG = '1 day' WAREHOUSE = clone_wh AS SELECT id FROM t",
                "Dynamic table D3 successfully created.", ENGINE_ONLY},
            {"CREATE TABLE t3 CLONE d3",
                "REFUSED SQL compilation error: Transient object cannot be cloned to a "
                + "permanent object.", ENGINE_ONLY},
            {"CREATE TRANSIENT TABLE t3 CLONE d3",
                "Table T3 successfully created.", ENGINE_ONLY},
        });
    }
}
