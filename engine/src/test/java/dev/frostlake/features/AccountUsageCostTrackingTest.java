/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.features;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The statements a cost-tracking script reads SNOWFLAKE.ACCOUNT_USAGE with: refresh compute per dynamic table,
 * warehouse metering, automatic clustering, serverless metering and storage per table. The views are the account's,
 * read by ACCOUNTADMIN or by a role granted IMPORTED PRIVILEGES on the SNOWFLAKE database and by no other, and they
 * answer no rows here: an account fills them hours after the fact. Two statements of such a script stay refused, as
 * the documentation has them: ROWS is a reserved word, so the column of that name is read quoted, and the refresh
 * history function takes its documented arguments alone.
 */
public class AccountUsageCostTrackingTest extends MeasuredCellsTestSupport {

    private static final String REFRESHES = """
        SELECT r.name AS dynamic_table,
               COUNT(DISTINCT r.query_id) AS refreshes,
               COUNT_IF(r.refresh_action = 'FULL') AS full_refreshes,
               SUM(q.credits_attributed_compute) AS credits,
               SUM(q.credits_attributed_compute) / NULLIF(COUNT(DISTINCT r.query_id), 0) AS credits_per_refresh
        FROM snowflake.account_usage.dynamic_table_refresh_history r
        JOIN snowflake.account_usage.query_attribution_history q
            ON q.query_id = r.query_id OR q.root_query_id = r.query_id
        WHERE r.database_name = 'TEST_DB' AND r.schema_name = 'TEST_SCHEMA'
          AND r.refresh_start_time BETWEEN $test_start AND $test_end
        GROUP BY 1
        ORDER BY credits DESC""";

    private static final String WAREHOUSE_METERING = """
        SELECT warehouse_name,
               SUM(credits_used_compute) AS compute_credits,
               SUM(credits_attributed_compute_queries) AS attributed_to_queries,
               SUM(credits_used_compute) - SUM(credits_attributed_compute_queries) AS idle_credits,
               SUM(credits_used_cloud_services) AS cloud_services_credits
        FROM snowflake.account_usage.warehouse_metering_history
        WHERE warehouse_name = 'COMPUTE_WH'
          AND start_time BETWEEN $test_start AND $test_end
        GROUP BY 1""";

    private static final String CLUSTERING = """
        SELECT table_name, SUM(credits_used) AS credits, SUM(num_rows_reclustered) AS rows_reclustered
        FROM snowflake.account_usage.automatic_clustering_history
        WHERE database_name = 'TEST_DB' AND schema_name = 'TEST_SCHEMA'
          AND start_time BETWEEN $test_start AND $test_end
        GROUP BY 1
        ORDER BY credits DESC""";

    private static final String STORAGE = """
        SELECT table_name, is_transient,
               active_bytes / 1e9 AS active_gb,
               time_travel_bytes / 1e9 AS time_travel_gb,
               failsafe_bytes / 1e9 AS failsafe_gb
        FROM snowflake.account_usage.table_storage_metrics
        WHERE table_catalog = 'TEST_DB' AND table_schema = 'TEST_SCHEMA' AND deleted = FALSE
        ORDER BY active_gb DESC""";

    private static final String METERING_HEAD =
        "SELECT name AS pipe, SUM(credits_used) AS credits, SUM(bytes) / 1e9 AS gb, ";

    private static final String METERING_TAIL = """
         AS rows_ingested
        FROM snowflake.account_usage.metering_history
        WHERE service_type = 'SNOWPIPE_STREAMING'
          AND database_name = 'TEST_DB' AND schema_name = 'TEST_SCHEMA'
          AND start_time BETWEEN $test_start AND $test_end
        GROUP BY 1
        ORDER BY credits DESC""";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "an account's usage views fill with its own history");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("SET test_start = '2026-10-21 00:00:00'::TIMESTAMP_LTZ");
        engine.execute("SET test_end = CURRENT_TIMESTAMP()");
    }

    @Test
    public void theAccountAdministratorReadsEveryView() {
        engine.execute("USE ROLE ACCOUNTADMIN");
        assertEngineAnswer("", REFRESHES);
        assertEngineAnswer("", WAREHOUSE_METERING);
        assertEngineAnswer("", CLUSTERING);
        assertEngineAnswer("", STORAGE);
        assertEngineAnswer("", METERING_HEAD + "SUM(\"ROWS\")" + METERING_TAIL);
        assertEngineShape("WAREHOUSE_NAME:VARCHAR(134217728), COMPUTE_CREDITS:NUMBER(38,9),"
            + " ATTRIBUTED_TO_QUERIES:NUMBER(38,9), IDLE_CREDITS:NUMBER(38,9), CLOUD_SERVICES_CREDITS:NUMBER(38,9)",
            WAREHOUSE_METERING);
    }

    @Test
    public void aRoleGrantedTheSharesPrivilegesReadsThemToo() {
        final String refused = "REFUSED SQL compilation error: | Schema 'SNOWFLAKE.ACCOUNT_USAGE' does not exist or"
            + " not authorized. Your primary role <ROLE> must have USAGE or any other privilege granted on SCHEMA"
            + " SNOWFLAKE.ACCOUNT_USAGE.";
        assertEngineAnswer(refused, WAREHOUSE_METERING);
        assertEngineAnswer(refused, STORAGE);
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("GRANT IMPORTED PRIVILEGES ON DATABASE SNOWFLAKE TO ROLE SYSADMIN");
        engine.execute("USE ROLE SYSADMIN");
        try {
            assertEngineAnswer("", REFRESHES);
            assertEngineAnswer("", WAREHOUSE_METERING);
            assertEngineAnswer("", CLUSTERING);
            assertEngineAnswer("", STORAGE);
        } finally {
            engine.execute("USE ROLE ACCOUNTADMIN");
            engine.execute("REVOKE IMPORTED PRIVILEGES ON DATABASE SNOWFLAKE FROM ROLE SYSADMIN");
            engine.execute("USE ROLE SYSADMIN");
        }
    }

    /** ROWS is reserved (documented): a column of that name is no bare reference, and reads between quotes. */
    @Test
    public void theColumnNamedRowsIsReadQuoted() {
        engine.execute("USE ROLE ACCOUNTADMIN");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 79 unexpected 'rows'."
            + " | syntax error line 1 at position 85 unexpected 'AS'. | syntax error line 1 at position 88 unexpected"
            + " 'rows_ingested'.", METERING_HEAD + "SUM(rows)" + METERING_TAIL);
        assertEngineAnswer("", METERING_HEAD + "SUM(\"ROWS\")" + METERING_TAIL);
        assertEngineAnswer("ROWS|NUMBER(38,0)", "DESCRIBE VIEW snowflake.account_usage.metering_history"
            + " ->> SELECT \"name\", \"type\" FROM $1 WHERE \"name\" = 'ROWS'");
    }

    /** The function's arguments are the documented six; a script's REFRESH_TIME_RANGE_START is none of them. */
    @Test
    public void theRefreshHistoryFunctionTakesItsDocumentedArguments() {
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 20 | invalid argument for function"
            + " [DYNAMIC_TABLE_REFRESH_HISTORY] unexpected argument [REFRESH_TIME_RANGE_START] at position 1,",
            "SELECT * FROM TABLE(test_db.information_schema.dynamic_table_refresh_history("
                + "REFRESH_TIME_RANGE_START => DATEADD('hour', -1, CURRENT_TIMESTAMP()), RESULT_LIMIT => 10000))");
        assertEngineAnswer("0", "SELECT COUNT(*) FROM TABLE(test_db.information_schema.dynamic_table_refresh_history("
            + "DATA_TIMESTAMP_START => DATEADD('hour', -1, CURRENT_TIMESTAMP()),"
            + " DATA_TIMESTAMP_END => CURRENT_TIMESTAMP(), RESULT_LIMIT => 10000, NAME_PREFIX => 'TEST_DB.TEST_SCHEMA',"
            + " ERROR_ONLY => FALSE))");
    }
}
