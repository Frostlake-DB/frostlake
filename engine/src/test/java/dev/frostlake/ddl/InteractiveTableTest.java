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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Interactive tables, as documented: CREATE [OR REPLACE] INTERACTIVE TABLE [IF NOT EXISTS] … CLUSTER BY (…) AS a
 * query makes a table a session reads as any other, SHOW INTERACTIVE TABLES lists it, and of the statements that
 * change rows only INSERT OVERWRITE writes it. An interactive table that refreshes itself — one written with a
 * TARGET_LAG — is not made here and is refused as a feature. No account ran these statements: every answer is the
 * engine's own, held to the documentation.
 */
public class InteractiveTableTest extends MeasuredCellsTestSupport {

    private static final String OK = "Statement executed successfully.";
    private static final String CREATED = "Table IT_ORDERS successfully created.";
    private static final String LISTING = "SHOW INTERACTIVE TABLES LIKE 'IT_%'";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the statements here are held to the documentation alone");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("CREATE TABLE it_source (id INT, region VARCHAR, amount NUMBER(10,2))");
        engine.execute("INSERT INTO it_source VALUES (1, 'eu', 10.50), (2, 'us', 20.25), (3, 'eu', 5.00)");
    }

    @AfterEach
    public void leaveTheInteractiveWarehouse() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("USE WAREHOUSE COMPUTE_WH");
        engine.execute("DROP WAREHOUSE IF EXISTS it_wh");
    }

    @Test
    public void itIsCreatedFromAQueryAndReadAsATable() {
        assertEngineAnswer(CREATED, "CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id)"
            + " COMMENT = 'served' AS SELECT id, region, amount FROM it_source");
        assertEngineAnswer("1|eu|10.50 ;; 2|us|20.25 ;; 3|eu|5.00", "SELECT * FROM it_orders ORDER BY id");
        assertEngineAnswer("eu|15.50 ;; us|20.25",
            "SELECT region, SUM(amount) FROM it_orders GROUP BY region ORDER BY region");
        assertEngineAnswer("ID|NUMBER(38,0)|COLUMN|Y|null|N|N|null|null|null|null|null|null ;; "
            + "REGION|VARCHAR(16777216)|COLUMN|Y|null|N|N|null|null|null|null|null|null ;; "
            + "AMOUNT|NUMBER(10,2)|COLUMN|Y|null|N|N|null|null|null|null|null|null", "DESCRIBE TABLE it_orders");
        // The listing's cells of an automatic refresh are null, as a static interactive table's are (documented).
        assertEngineListing("<TIME>|IT_ORDERS|TEST_DB|TEST_SCHEMA|(id)|3|0|SYSADMIN|null|null|served|null|null|ROLE"
            + "|null|null|null", LISTING);
        assertEngineShape("created_on:TIMESTAMP_LTZ, name:VARCHAR(16777216), database_name:VARCHAR(16777216),"
            + " schema_name:VARCHAR(16777216), cluster_by:VARCHAR(16777216), rows:NUMBER(38,0), bytes:NUMBER(38,0),"
            + " owner:VARCHAR(16777216), target_lag:VARCHAR(16777216), refresh_warehouse:VARCHAR(16777216),"
            + " comment:VARCHAR(16777216), text:VARCHAR(16777216), scheduling_state:VARCHAR(16777216),"
            + " owner_role_type:VARCHAR(16777216), initialization_warehouse:VARCHAR(16777216),"
            + " last_completed_refresh_state:VARCHAR(16777216), latest_data_timestamp:TIMESTAMP_LTZ", LISTING);
        // A table listing tells it apart by its is_interactive cell.
        assertEngineAnswer("IT_ORDERS|TABLE|Y ;; IT_SOURCE|TABLE|N",
            "SHOW TABLES LIKE 'IT_%' ->> SELECT \"name\", \"kind\", \"is_interactive\" FROM $1 ORDER BY 1");
        assertEngineAnswer("IT_ORDERS|YES ;; IT_SOURCE|NO", "SELECT table_name, is_interactive FROM"
            + " information_schema.tables WHERE table_name LIKE 'IT!_%' ESCAPE '!' ORDER BY 1");
    }

    @Test
    public void theDocumentedFormsAreRead() {
        engine.execute("CREATE TAG it_tag");
        assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE TABLE it_orders CLUSTER BY (region, id)"
            + " AS SELECT * FROM it_source");
        assertEngineAnswer("IT_ORDERS already exists, statement succeeded.",
            "CREATE INTERACTIVE TABLE IF NOT EXISTS it_orders CLUSTER BY (id) AS SELECT id FROM it_source");
        assertEngineAnswer("3", "SELECT COUNT(region) FROM it_orders");
        // Columns named before the key, a comment and tags after it, the query last.
        assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE TABLE it_orders (order_id, area) CLUSTER BY (area)"
            + " COMMENT = 'renamed' WITH TAG (it_tag = 'v') AS SELECT id, region FROM it_source");
        assertEngineAnswer("1|eu ;; 2|us ;; 3|eu", "SELECT order_id, area FROM it_orders ORDER BY 1");
        assertEngineAnswer("v", "SELECT SYSTEM$GET_TAG('it_tag', 'it_orders', 'TABLE')");
        assertEngineListing("<TIME>|IT_ORDERS|TEST_DB|TEST_SCHEMA|(area)|3|0|SYSADMIN|null|null|renamed|null|null|ROLE"
            + "|null|null|null", LISTING);
        assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE TABLE it_orders (order_id INT, area VARCHAR)"
            + " CLUSTER BY (order_id) AS SELECT id, region FROM it_source");
        // The listing reads a scope as a table listing does.
        assertEngineAnswer("IT_ORDERS", "SHOW INTERACTIVE TABLES IN SCHEMA test_db.test_schema ->> SELECT \"name\""
            + " FROM $1");
        assertEngineAnswer("IT_ORDERS", "SHOW INTERACTIVE TABLES IN DATABASE test_db ->> SELECT \"name\" FROM $1");
        assertEngineAnswer("IT_ORDERS", "SHOW INTERACTIVE TABLES IN ACCOUNT ->> SELECT \"name\" FROM $1");
        assertEngineAnswer("IT_ORDERS", "SHOW INTERACTIVE TABLES STARTS WITH 'IT_O' LIMIT 1 ->> SELECT \"name\""
            + " FROM $1");
        assertEngineAnswer("", "SHOW INTERACTIVE TABLES LIKE 'IT_SOURCE'");
        // It is dropped as a table is.
        assertEngineAnswer("IT_ORDERS successfully dropped.", "DROP TABLE it_orders");
        assertEngineAnswer("", LISTING);
    }

    @Test
    public void whatItMustBeWrittenWith() {
        final String refused = "REFUSED SQL compilation error: | Invalid operation CREATE INTERACTIVE TABLE: an"
            + " interactive table ";
        assertEngineAnswer(refused + "requires a CLUSTER BY clause.",
            "CREATE INTERACTIVE TABLE it_orders AS SELECT id FROM it_source");
        assertEngineAnswer(refused + "is created from a query, AS SELECT.",
            "CREATE INTERACTIVE TABLE it_orders (id INT) CLUSTER BY (id)");
        assertEngineAnswer(refused + "is created from a query, AS SELECT.",
            "CREATE INTERACTIVE TABLE it_orders LIKE it_source");
        assertEngineAnswer(refused + "is created from a query, AS SELECT.",
            "CREATE INTERACTIVE TABLE it_orders CLONE it_source");
        assertEngineAnswer("REFUSED Unsupported feature 'CREATE OR ALTER INTERACTIVE TABLE'.",
            "CREATE OR ALTER INTERACTIVE TABLE it_orders (id INT) CLUSTER BY (id)");
        // One that refreshes itself is not made here.
        assertEngineAnswer("REFUSED Unsupported feature 'TARGET_LAG of an interactive table'.",
            "CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) TARGET_LAG = '5 minutes' WAREHOUSE = compute_wh"
                + " AS SELECT id FROM it_source");
        assertEngineAnswer("REFUSED Unsupported feature 'WAREHOUSE of an interactive table'.",
            "CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) WAREHOUSE = compute_wh AS SELECT id FROM it_source");
        // A key of a column the table has not is refused as a table's is.
        assertRefusedHolding("NOSUCH", "CREATE INTERACTIVE TABLE it_orders CLUSTER BY (nosuch) AS SELECT id FROM"
            + " it_source");
        // It is created with a standard warehouse (documented).
        engine.execute("CREATE INTERACTIVE WAREHOUSE it_wh");
        assertEngineAnswer(refused + "is created with a standard warehouse, not an interactive warehouse.",
            "CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) AS SELECT id FROM it_source");
        engine.execute("USE WAREHOUSE COMPUTE_WH");
        assertEngineAnswer("", LISTING);
        // The spellings the documentation does not show stay syntax errors.
        assertRefusedHolding("syntax error line 1 at position 17 unexpected 'INTERACTIVE'.",
            "CREATE TRANSIENT INTERACTIVE TABLE it_orders CLUSTER BY (id) AS SELECT 1 AS id");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 23 unexpected"
            + " 'TABLES'.", "SHOW TERSE INTERACTIVE TABLES");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 17 unexpected"
            + " 'TABLE'.", "DROP INTERACTIVE TABLE it_orders");
        assertRefusedHolding("syntax error line 1 at position", "DESCRIBE INTERACTIVE TABLE it_orders");
        assertRefusedHolding("syntax error line 1 at position", "UNDROP INTERACTIVE TABLE it_orders");
    }

    @Test
    public void onlyAnOverwriteChangesItsRows() {
        engine.execute("CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) AS SELECT id, region FROM it_source");
        final String refused = "REFUSED SQL compilation error: | Invalid operation ";
        final String tail = " on table 'IT_ORDERS': it is an interactive table.";
        assertEngineAnswer(refused + "INSERT" + tail, "INSERT INTO it_orders VALUES (4, 'ap')");
        assertEngineAnswer(refused + "INSERT" + tail, "INSERT INTO test_schema.it_orders SELECT id, region FROM"
            + " it_source");
        assertEngineAnswer(refused + "UPDATE" + tail, "UPDATE it_orders SET region = 'x'");
        assertEngineAnswer(refused + "DELETE" + tail, "DELETE FROM test_db.test_schema.it_orders WHERE id = 1");
        assertEngineAnswer(refused + "MERGE" + tail, "MERGE INTO it_orders t USING it_source s ON t.id = s.id"
            + " WHEN MATCHED THEN UPDATE SET region = s.region");
        assertEngineAnswer(refused + "COPY INTO" + tail, "COPY INTO it_orders FROM @~/it_files");
        assertEngineAnswer("3", "SELECT COUNT(*) FROM it_orders");
        // INSERT OVERWRITE is the one statement that writes it (documented).
        assertEngineAnswer("1", "INSERT OVERWRITE INTO it_orders VALUES (9, 'ap')");
        assertEngineAnswer("9|ap", "SELECT * FROM it_orders");
        assertEngineAnswer("2", "INSERT OVERWRITE INTO it_orders SELECT id, region FROM it_source WHERE region = 'eu'");
        assertEngineAnswer("1|eu ;; 3|eu", "SELECT * FROM it_orders ORDER BY id");
        // The source table still takes every statement.
        assertEngineAnswer("1", "DELETE FROM it_source WHERE id = 2");
    }

    @Test
    public void refreshSuspendAndResumeAreAnAutomaticRefreshsAlone() {
        engine.execute("CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) AS SELECT id FROM it_source");
        final String refused = "REFUSED SQL compilation error: | Invalid operation ";
        final String tail = " on table 'IT_ORDERS': it is a static interactive table.";
        assertEngineAnswer(refused + "REFRESH" + tail, "ALTER INTERACTIVE TABLE it_orders REFRESH");
        assertEngineAnswer(refused + "SUSPEND" + tail, "ALTER INTERACTIVE TABLE it_orders SUSPEND");
        assertEngineAnswer(refused + "RESUME" + tail, "ALTER INTERACTIVE TABLE IF EXISTS it_orders RESUME");
        assertEngineAnswer("REFUSED SQL compilation error: Object found is of type 'TABLE', not specified type"
            + " 'INTERACTIVE_TABLE'.", "ALTER INTERACTIVE TABLE it_source REFRESH");
        assertRefusedHolding("Table 'TEST_DB.TEST_SCHEMA.IT_NONE' does not exist or not authorized.",
            "ALTER INTERACTIVE TABLE it_none REFRESH");
        assertEngineAnswer(OK, "ALTER INTERACTIVE TABLE IF EXISTS it_none REFRESH");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected"
            + " 'RECLUSTER'.", "ALTER INTERACTIVE TABLE it_orders RECLUSTER");
    }

    @Test
    public void theKindSurvivesARenameAndACloneIsTheTableItIsWrittenAs() {
        engine.execute("CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) AS SELECT id FROM it_source");
        assertEngineAnswer(OK, "ALTER TABLE it_orders RENAME TO it_renamed");
        assertEngineAnswer("IT_RENAMED", LISTING + " ->> SELECT \"name\" FROM $1");
        // CREATE TABLE … CLONE makes a table, which takes every statement.
        assertEngineAnswer("Table IT_COPY successfully created.", "CREATE TABLE it_copy CLONE it_renamed");
        assertEngineAnswer("IT_RENAMED", LISTING + " ->> SELECT \"name\" FROM $1 ORDER BY 1");
        assertEngineAnswer("3", "DELETE FROM it_copy");
        assertEngineAnswer(OK, "COMMENT ON TABLE it_renamed IS 'kept'");
        assertEngineAnswer("kept", LISTING + " ->> SELECT \"comment\" FROM $1 WHERE \"name\" = 'IT_RENAMED'");
    }

    @Test
    public void whatElseAnInteractiveTableDoesNotTake() {
        engine.execute("CREATE INTERACTIVE TABLE it_orders CLUSTER BY (id) AS SELECT id, region FROM it_source");
        final String refused = "REFUSED SQL compilation error: | Invalid operation ";
        final String tail = " on table 'IT_ORDERS': it is an interactive table.";
        // Its columns are its query's: none is added and none dropped (documented).
        assertEngineAnswer(refused + "ADD COLUMN" + tail, "ALTER TABLE it_orders ADD COLUMN extra INT");
        assertEngineAnswer(refused + "DROP COLUMN" + tail, "ALTER TABLE it_orders DROP COLUMN region");
        assertEngineAnswer(refused + "DROP COLUMN" + tail, "ALTER TABLE it_orders DROP region");
        // It takes no stream (documented).
        assertEngineAnswer(refused + "CREATE STREAM" + tail, "CREATE STREAM it_stream ON TABLE it_orders");
        // A comment on a column, and the table's own, are set as a table's are (documented).
        assertEngineAnswer(OK, "ALTER TABLE it_orders ALTER COLUMN region COMMENT 'where'");
        assertEngineAnswer(OK, "ALTER TABLE it_orders SET COMMENT = 'served'");
        assertEngineAnswer("served", LISTING + " ->> SELECT \"comment\" FROM $1");
        assertEngineAnswer("ID ;; REGION", "DESCRIBE TABLE it_orders ->> SELECT \"name\" FROM $1");
    }

    @Test
    public void thePrivilegeToCreateOneIsGrantedByItsWords() {
        engine.execute("CREATE ROLE it_role");
        assertEngineAnswer(OK, "GRANT CREATE INTERACTIVE TABLE ON SCHEMA test_schema TO ROLE it_role");
        assertEngineAnswer("CREATE INTERACTIVE TABLE", "SHOW GRANTS TO ROLE it_role ->> SELECT \"privilege\" FROM $1"
            + " WHERE \"granted_on\" = 'SCHEMA'");
        assertEngineAnswer("Statement executed successfully. 1 objects affected.",
            "REVOKE CREATE INTERACTIVE TABLE ON SCHEMA test_schema FROM ROLE it_role");
    }

    @Test
    public void theWordStaysAName() {
        assertEngineAnswer("Table INTERACTIVE successfully created.",
            "CREATE TABLE interactive (interactive INT, \"table\" INT)");
        assertEngineAnswer("1", "INSERT INTO interactive VALUES (1, 2)");
        assertEngineAnswer("1|2", "SELECT interactive, \"table\" FROM interactive");
        assertEngineAnswer(OK, "ALTER TABLE interactive RENAME COLUMN interactive TO tables");
        assertEngineAnswer("1", "SELECT interactive.tables FROM interactive interactive");
        assertEngineAnswer("INTERACTIVE", "SHOW TABLES LIKE 'interactive' ->> SELECT \"name\" FROM $1");
        assertEngineAnswer("Schema INTERACTIVE successfully created.", "CREATE SCHEMA interactive");
        assertEngineAnswer("Table TABLES successfully created.", "CREATE TABLE interactive.tables (a INT)");
        assertEngineAnswer("TABLES", "SHOW TABLES IN interactive ->> SELECT \"name\" FROM $1");
        assertEngineAnswer("INTERACTIVE successfully dropped.", "DROP SCHEMA interactive");
    }
}
