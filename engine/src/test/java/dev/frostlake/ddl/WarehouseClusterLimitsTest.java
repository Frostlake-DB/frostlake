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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What a warehouse's cluster counts and its resource monitor have to be (documented): MIN_CLUSTER_COUNT is 1 to
 * MAX_CLUSTER_COUNT, whichever of the two a statement writes, and RESOURCE_MONITOR names a monitor the account has.
 * A refused statement changes nothing. The refusals take the sentences of their nearest neighbours, a count of zero
 * and a monitor that is not there, so the class runs on the embedded engine.
 */
public class WarehouseClusterLimitsTest extends MeasuredCellsTestSupport {

    private static final String COUNTS = "SELECT \"min_cluster_count\", \"max_cluster_count\", \"resource_monitor\" "
        + "FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the refusals' sentences are the engine's own");
    }

    @Override
    protected void teardownTest() {
        if (!isLiveSnowflake()) {
            actAsAccountAdministrator();
            engine.execute("DROP WAREHOUSE IF EXISTS wcl_w");
            engine.execute("DROP WAREHOUSE IF EXISTS wcl_none");
            engine.execute("DROP RESOURCE MONITOR IF EXISTS wcl_m");
        }
    }

    private static String invalid(final int value, final String property) {
        return "REFUSED SQL compilation error: | invalid value '" + value + "' for property '" + property + "'";
    }

    private void assertCounts(final String expected) {
        engine.execute("SHOW WAREHOUSES LIKE 'WCL_W'");
        assertAnswer(expected, COUNTS);
    }

    @Test
    public void aNewWarehousesLowerCountIsAtMostItsUpperCount() {
        assertAnswer(invalid(5, "MIN_CLUSTER_COUNT"),
            "CREATE WAREHOUSE wcl_none MIN_CLUSTER_COUNT = 5 MAX_CLUSTER_COUNT = 2");
        assertAnswer(invalid(5, "MIN_CLUSTER_COUNT"),
            "CREATE WAREHOUSE wcl_none MAX_CLUSTER_COUNT = 2 MIN_CLUSTER_COUNT = 5");
        // Unwritten, the upper count is 1.
        assertAnswer(invalid(2, "MIN_CLUSTER_COUNT"), "CREATE WAREHOUSE wcl_none MIN_CLUSTER_COUNT = 2");
        assertAnswer(invalid(0, "MAX_CLUSTER_COUNT"), "CREATE WAREHOUSE wcl_none MAX_CLUSTER_COUNT = 0");
        assertAnswer(invalid(0, "MIN_CLUSTER_COUNT"), "CREATE WAREHOUSE wcl_none MIN_CLUSTER_COUNT = 0");
        engine.execute("SHOW WAREHOUSES LIKE 'WCL_NONE'");
        assertAnswer("0", "SELECT COUNT(*) FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
        assertAnswer("Warehouse WCL_W successfully created.",
            "CREATE WAREHOUSE wcl_w MIN_CLUSTER_COUNT = 3 MAX_CLUSTER_COUNT = 3");
        assertCounts("3|3|null");
    }

    @Test
    public void anAlteredCountIsJudgedAgainstTheOtherAsItStands() {
        engine.execute("CREATE WAREHOUSE wcl_w MIN_CLUSTER_COUNT = 2 MAX_CLUSTER_COUNT = 4");
        assertAnswer(invalid(5, "MIN_CLUSTER_COUNT"), "ALTER WAREHOUSE wcl_w SET MIN_CLUSTER_COUNT = 5");
        assertAnswer(invalid(1, "MAX_CLUSTER_COUNT"), "ALTER WAREHOUSE wcl_w SET MAX_CLUSTER_COUNT = 1");
        assertAnswer(invalid(0, "MAX_CLUSTER_COUNT"), "ALTER WAREHOUSE wcl_w SET MAX_CLUSTER_COUNT = 0");
        // Nothing of a refused statement is applied, the properties written before the refused one neither.
        assertAnswer(invalid(9, "MIN_CLUSTER_COUNT"),
            "ALTER WAREHOUSE wcl_w SET COMMENT = 'changed' MAX_CLUSTER_COUNT = 6 MIN_CLUSTER_COUNT = 9");
        assertCounts("2|4|null");
        engine.execute("SHOW WAREHOUSES LIKE 'WCL_W'");
        assertAnswer("", "SELECT \"comment\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
        assertAnswer("Statement executed successfully.",
            "ALTER WAREHOUSE wcl_w SET MIN_CLUSTER_COUNT = 6 MAX_CLUSTER_COUNT = 6");
        assertAnswer("Statement executed successfully.", "ALTER WAREHOUSE wcl_w SET MIN_CLUSTER_COUNT = 1");
        assertAnswer("Statement executed successfully.", "ALTER WAREHOUSE wcl_w SET MAX_CLUSTER_COUNT = 1");
        assertCounts("1|1|null");
    }

    @Test
    public void aResourceMonitorHasToBeThere() {
        final String missing = "REFUSED SQL compilation error: | Resource monitor 'WCL_M' does not exist or not "
            + "authorized. Your primary role <ROLE> must have at least one privilege granted on RESOURCE MONITOR WCL_M.";
        actAsAccountAdministrator();
        assertAnswer(missing, "CREATE WAREHOUSE wcl_none RESOURCE_MONITOR = wcl_m");
        engine.execute("CREATE WAREHOUSE wcl_w");
        assertAnswer(missing, "ALTER WAREHOUSE wcl_w SET RESOURCE_MONITOR = wcl_m");
        assertCounts("1|1|null");
        engine.execute("CREATE RESOURCE MONITOR wcl_m WITH CREDIT_QUOTA = 10");
        assertAnswer("Statement executed successfully.", "ALTER WAREHOUSE wcl_w SET RESOURCE_MONITOR = wcl_m");
        assertCounts("1|1|WCL_M");
        assertAnswer("Warehouse WCL_W successfully created.",
            "CREATE OR REPLACE WAREHOUSE wcl_w RESOURCE_MONITOR = \"WCL_M\"");
        assertCounts("1|1|WCL_M");
    }
}
