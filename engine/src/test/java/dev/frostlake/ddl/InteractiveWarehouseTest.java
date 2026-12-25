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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.commands.InteractiveWarehouses;
import dev.frostlake.metastore.model.Warehouse;
import dev.frostlake.query.MeasuredCellsTestSupport;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Interactive warehouses, as documented: CREATE [OR REPLACE] INTERACTIVE WAREHOUSE [IF NOT EXISTS] with its TABLES
 * list, properties, tags and parameters, ALTER WAREHOUSE … ADD | DROP TABLES and … SET | UNSET FALLBACK_WAREHOUSE,
 * the INTERACTIVE type and the tables SHOW WAREHOUSES lists, and what such a warehouse refuses. The engine has no
 * compute, so a warehouse is what the catalog records of it, beside the timeout it holds a statement to. No account ran these
 * statements: every answer is the engine's own, held to the documentation.
 */
public class InteractiveWarehouseTest extends MeasuredCellsTestSupport {

    private static final String OK = "Statement executed successfully.";
    private static final String CREATED = "Warehouse IW_WH successfully created.";
    private static final String UNAUTHORIZED = " does not exist or not authorized. Your primary role <ROLE> must have"
        + " at least one privilege granted on ";

    /** The warehouse the session stands in while the cells run, a standard one. */
    private String sessionWarehouse;

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "an account's warehouses are not this suite's to create");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        sessionWarehouse = engine.getCatalog().getCurrentWarehouse();
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS iw_fallback WAREHOUSE_SIZE = 'SMALL'");
        engine.execute("CREATE TABLE iw_t1 (a INT)");
        engine.execute("CREATE TABLE iw_t2 (a INT)");
        standInSessionWarehouse();
    }

    private void standInSessionWarehouse() {
        engine.execute("USE WAREHOUSE " + (sessionWarehouse == null ? "COMPUTE_WH" : sessionWarehouse));
    }

    @AfterEach
    public void dropTheWarehouses() {
        if (isLiveSnowflake()) {
            return;
        }
        standInSessionWarehouse();
        for (final String name : new String[] {"iw_wh", "iw_wh2", "iw_std", "iw_fallback", "iw_other", "interactive",
            "tables"}) {
            engine.execute("DROP WAREHOUSE IF EXISTS " + name);
        }
    }

    /** Cells of the warehouse's SHOW WAREHOUSES row, joined by a bar. */
    private String shown(final String name, final String... columns) {
        final ResultSet rs = engine.executeQuery("SHOW WAREHOUSES LIKE '" + name + "'");
        final Row row = soleRowWhere(rs, "name", name);
        final StringBuilder cells = new StringBuilder();
        for (final String column : columns) {
            cells.append(cells.length() == 0 ? "" : "|").append(cell(rs, row, column));
        }
        return cells.toString();
    }

    /** A parameter's value and the level it is set at, as SHOW PARAMETERS … FOR WAREHOUSE tells them. */
    private String parameter(final String name, final String key) {
        final ResultSet rs = engine.executeQuery("SHOW PARAMETERS LIKE '" + key + "' FOR WAREHOUSE " + name);
        final Row row = soleRowWhere(rs, "key", key);
        return cell(rs, row, "value") + "@" + cell(rs, row, "level");
    }

    @Test
    public void aWarehouseWithAFallbackIsCreatedAndGivenTables() {
        assertEngineAnswer(CREATED, "CREATE INTERACTIVE WAREHOUSE IF NOT EXISTS iw_wh WAREHOUSE_SIZE = 'SMALL'"
            + " AUTO_SUSPEND = 86400 AUTO_RESUME = TRUE FALLBACK_WAREHOUSE = iw_fallback");
        assertEquals("IW_WH|STARTED|INTERACTIVE|Small|1|1|86400|true|null",
            shown("IW_WH", "name", "state", "type", "size", "min_cluster_count", "max_cluster_count", "auto_suspend",
                "auto_resume", "tables"));
        assertEquals("IW_FALLBACK@WAREHOUSE", parameter("iw_wh", "FALLBACK_WAREHOUSE"));
        // IF NOT EXISTS leaves the warehouse that is there as it is.
        assertEngineAnswer("IW_WH already exists, statement succeeded.",
            "CREATE INTERACTIVE WAREHOUSE IF NOT EXISTS iw_wh WAREHOUSE_SIZE = 'LARGE'");
        assertEquals("Small", shown("IW_WH", "size"));
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh ADD TABLES (iw_t1, iw_t2)");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1,TEST_DB.TEST_SCHEMA.IW_T2", shown("IW_WH", "tables"));
    }

    @Test
    public void aNewInteractiveWarehouseStartsFromItsDocumentedDefaults() {
        assertEngineAnswer(CREATED, "CREATE INTERACTIVE WAREHOUSE iw_wh");
        // X-Small, running, no automatic suspension or resumption, no table; neither a constraint nor a generation.
        assertEngineListing("IW_WH|STARTED|INTERACTIVE|X-Small|1|1|1|0|0|N|Y|null|false| 100|0|0|0|<TIME>|<TIME>"
                + "|<TIME>|SYSADMIN||false|8|null|1|0|0|0|514c3cc1-bfed-3e96-a2fb-8ce076209314|STANDARD|ROLE|null"
                + "|null|null|null|null|null",
            "SHOW WAREHOUSES LIKE 'IW_WH'");
        assertEngineShape("name:VARCHAR(16777216), state:VARCHAR(16777216), type:VARCHAR(16777216),"
                + " size:VARCHAR(16777216), min_cluster_count:NUMBER(9,0), max_cluster_count:NUMBER(9,0),"
                + " started_clusters:NUMBER(9,0), running:NUMBER(9,0), queued:NUMBER(9,0),"
                + " is_default:VARCHAR(16777216), is_current:VARCHAR(16777216), auto_suspend:NUMBER(9,0),"
                + " auto_resume:VARCHAR(16777216), available:VARCHAR(16777216), provisioning:VARCHAR(16777216),"
                + " quiescing:VARCHAR(16777216), other:VARCHAR(16777216), created_on:TIMESTAMP_LTZ,"
                + " resumed_on:TIMESTAMP_LTZ, updated_on:TIMESTAMP_LTZ, owner:VARCHAR(16777216),"
                + " comment:VARCHAR(16777216), enable_query_acceleration:VARCHAR(16777216),"
                + " query_acceleration_max_scale_factor:NUMBER(9,0), resource_monitor:VARCHAR(16777216),"
                + " actives:NUMBER(9,0), pendings:NUMBER(9,0), failed:NUMBER(9,0), suspended:NUMBER(9,0),"
                + " uuid:VARCHAR(16777216), scaling_policy:VARCHAR(16777216), owner_role_type:VARCHAR(16777216),"
                + " resource_constraint:VARCHAR(16777216), generation:VARCHAR(16777216),"
                + " query_throughput_multiplier:NUMBER(9,0), max_query_performance_level:VARCHAR(16777216),"
                + " disabled_reasons:VARCHAR(16777216), tables:VARCHAR(16777216)",
            "SHOW WAREHOUSES LIKE 'IW_WH'");
        assertEngineListing("<TIME>|IW_WH|WAREHOUSE", "DESCRIBE WAREHOUSE iw_wh");
        // The statement timeout is five seconds, and no fallback warehouse is named.
        assertEquals("@", parameter("iw_wh", "FALLBACK_WAREHOUSE"));
        assertEquals("5@", parameter("iw_wh", "STATEMENT_TIMEOUT_IN_SECONDS"));
        assertEquals("8@", parameter("iw_wh", "MAX_CONCURRENCY_LEVEL"));
        // The new warehouse is the session's, as any warehouse a session creates is.
        assertEngineAnswer("IW_WH", "SELECT CURRENT_WAREHOUSE()");
    }

    @Test
    public void everyDocumentedClauseIsRead() {
        engine.execute("CREATE TAG iw_tag");
        engine.execute("CREATE RESOURCE MONITOR iw_rm WITH CREDIT_QUOTA = 10");
        try {
            assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE WAREHOUSE iw_wh TABLES (iw_t1, test_schema.iw_t2)"
                + " WITH WAREHOUSE_SIZE = XLARGE MAX_CLUSTER_COUNT = 3 MIN_CLUSTER_COUNT = 2 AUTO_SUSPEND = 3600"
                + " AUTO_RESUME = FALSE INITIALLY_SUSPENDED = TRUE RESOURCE_MONITOR = iw_rm"
                + " FALLBACK_WAREHOUSE = iw_fallback COMMENT = 'serving' WITH TAG (iw_tag = 'v')"
                + " MAX_CONCURRENCY_LEVEL = 4 STATEMENT_QUEUED_TIMEOUT_IN_SECONDS = 9"
                + " STATEMENT_TIMEOUT_IN_SECONDS = 30");
            assertEquals("SUSPENDED|INTERACTIVE|X-Large|2|3|3600|false|serving|IW_RM"
                    + "|TEST_DB.TEST_SCHEMA.IW_T1,TEST_DB.TEST_SCHEMA.IW_T2",
                shown("IW_WH", "state", "type", "size", "min_cluster_count", "max_cluster_count", "auto_suspend",
                    "auto_resume", "comment", "resource_monitor", "tables"));
            assertEquals("4@WAREHOUSE", parameter("iw_wh", "MAX_CONCURRENCY_LEVEL"));
            assertEquals("9@WAREHOUSE", parameter("iw_wh", "STATEMENT_QUEUED_TIMEOUT_IN_SECONDS"));
            // A statement timeout past five seconds is held at five (documented).
            assertEquals("5@WAREHOUSE", parameter("iw_wh", "STATEMENT_TIMEOUT_IN_SECONDS"));
            assertEngineAnswer("v", "SELECT SYSTEM$GET_TAG('iw_tag', 'iw_wh', 'WAREHOUSE')");
            // OR REPLACE makes the warehouse anew: nothing of the replaced one is kept.
            assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE WAREHOUSE iw_wh AUTO_SUSPEND = NULL");
            assertEquals("STARTED|INTERACTIVE|X-Small|null|false|null",
                shown("IW_WH", "state", "type", "size", "auto_suspend", "auto_resume", "tables"));
            // Every size up to 4X-Large is an interactive warehouse's.
            for (final String size : new String[] {"XSMALL", "'X-SMALL'", "SMALL", "MEDIUM", "LARGE", "'X-LARGE'",
                "XXLARGE", "X2LARGE", "'2X-LARGE'", "XXXLARGE", "X3LARGE", "'3X-LARGE'", "X4LARGE", "'4X-LARGE'"}) {
                assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE WAREHOUSE iw_wh WAREHOUSE_SIZE = " + size);
            }
            assertEquals("4X-Large", shown("IW_WH", "size"));
        } finally {
            standInSessionWarehouse();
            engine.execute("DROP WAREHOUSE IF EXISTS iw_wh");
            engine.execute("DROP RESOURCE MONITOR IF EXISTS iw_rm");
        }
    }

    @Test
    public void whatAnInteractiveWarehouseDoesNotTakeIsRefused() {
        final String create = "CREATE INTERACTIVE WAREHOUSE iw_wh ";
        final String invalid = "REFUSED SQL compilation error: | invalid property '";
        engine.execute("CREATE TAG iw_refused");
        assertEngineAnswer(invalid + "WAREHOUSE_TYPE' for 'WAREHOUSE'", create + "WAREHOUSE_TYPE = STANDARD");
        assertEngineAnswer(invalid + "SCALING_POLICY' for 'WAREHOUSE'", create + "SCALING_POLICY = ECONOMY");
        assertEngineAnswer(invalid + "ENABLE_QUERY_ACCELERATION' for 'WAREHOUSE'",
            create + "ENABLE_QUERY_ACCELERATION = TRUE");
        assertEngineAnswer(invalid + "QUERY_ACCELERATION_MAX_SCALE_FACTOR' for 'WAREHOUSE'",
            create + "QUERY_ACCELERATION_MAX_SCALE_FACTOR = 2");
        assertEngineAnswer(invalid + "GENERATION' for 'WAREHOUSE'", create + "GENERATION = '2'");
        assertEngineAnswer(invalid + "RESOURCE_CONSTRAINT' for 'WAREHOUSE'",
            create + "RESOURCE_CONSTRAINT = MEMORY_16X");
        assertEngineAnswer(invalid + "WAIT_FOR_COMPLETION' for 'WAREHOUSE'", create + "WAIT_FOR_COMPLETION = TRUE");
        // The two largest sizes are a standard warehouse's alone.
        assertEngineAnswer("REFUSED SQL compilation error: | invalid type of property 'X5LARGE' for 'WAREHOUSE_SIZE'",
            create + "WAREHOUSE_SIZE = X5LARGE");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid type of property '6X-LARGE' for 'WAREHOUSE_SIZE'",
            create + "WAREHOUSE_SIZE = '6X-LARGE'");
        // It suspends itself after an hour at the earliest.
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value '3599' for property 'AUTO_SUSPEND'",
            create + "AUTO_SUSPEND = 3599");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value '0' for property 'AUTO_SUSPEND'",
            create + "AUTO_SUSPEND = 0");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value '-1' for property 'AUTO_SUSPEND'",
            create + "AUTO_SUSPEND = -1");
        assertEngineAnswer("REFUSED SQL compilation error: | duplicate property 'AUTO_RESUME';",
            create + "AUTO_RESUME = TRUE TAG (iw_refused = 'v') AUTO_RESUME = FALSE");
        // The fallback warehouse is a standard warehouse that is there.
        assertEngineAnswer("REFUSED SQL compilation error: | Warehouse 'IW_NONE'" + UNAUTHORIZED + "WAREHOUSE IW_NONE.",
            create + "FALLBACK_WAREHOUSE = iw_none");
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_other");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value [IW_OTHER] for parameter"
            + " 'FALLBACK_WAREHOUSE'", create + "FALLBACK_WAREHOUSE = iw_other");
        // A table to attach must be there.
        assertEngineAnswer("REFUSED SQL compilation error: | Table 'TEST_DB.TEST_SCHEMA.IW_NONE'" + UNAUTHORIZED
            + "TABLE TEST_DB.TEST_SCHEMA.IW_NONE.", create + "TABLES (iw_t1, iw_none)");
        // A refused statement leaves no warehouse behind.
        assertEngineAnswer("", "SHOW WAREHOUSES LIKE 'IW_WH'");
        // OR REPLACE and IF NOT EXISTS do not go together (documented).
        assertEngineAnswer("REFUSED SQL compilation error: | options IF NOT EXISTS and OR REPLACE are incompatible.",
            "CREATE OR REPLACE INTERACTIVE WAREHOUSE IF NOT EXISTS iw_wh");
    }

    @Test
    public void theSpellingsTheDocumentationDoesNotShowStaySyntaxErrors() {
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected '('.",
            "CREATE WAREHOUSE iw_std TABLES (iw_t1)");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 56 unexpected"
            + " ''iw_fallback''.", "CREATE INTERACTIVE WAREHOUSE iw_wh FALLBACK_WAREHOUSE = 'iw_fallback'");
        // A word that is no property is refused as it is after a standard warehouse's name.
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected"
            + " '='.", "CREATE INTERACTIVE WAREHOUSE iw_wh FALLBACK = iw_fallback");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected"
            + " '='.", "CREATE WAREHOUSE iw_std FALLBACK = iw_fallback");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 7 unexpected"
            + " 'INTERACTIVE'.", "CREATE INTERACTIVE POOL iw_wh");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 17 unexpected"
            + " 'INTERACTIVE'.", "CREATE TRANSIENT INTERACTIVE WAREHOUSE iw_wh");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected"
            + " 'iw_wh'.", "ALTER INTERACTIVE WAREHOUSE iw_wh SUSPEND");
        final String syntax = "REFUSED SQL compilation error: | syntax error line 1 at position ";
        assertEngineAnswer(syntax + "27 unexpected 'iw_wh'.", "DROP INTERACTIVE WAREHOUSE iw_wh");
        assertEngineAnswer(syntax + "26 unexpected 'TABLE'.", "ALTER WAREHOUSE iw_wh ADD TABLE (iw_t1)");
        assertEngineAnswer(syntax + "34 unexpected ')'.", "ALTER WAREHOUSE iw_wh ADD TABLES ()");
        assertEngineAnswer(syntax + "33 unexpected 'iw_t1'.", "ALTER WAREHOUSE iw_wh ADD TABLES iw_t1");
        assertEngineAnswer(syntax + "22 unexpected 'TABLES'.", "ALTER WAREHOUSE iw_wh TABLES (iw_t1)");
    }

    /** An account answers this one so: its grammar lists warehouses of every type in one listing. */
    @Test
    public void thereIsNoListingOfInteractiveWarehousesAlone() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 17 unexpected 'WAREHOUSES'.",
            "SHOW INTERACTIVE WAREHOUSES");
    }

    @Test
    public void tablesAreAttachedAndDetached() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        engine.execute("CREATE DYNAMIC TABLE iw_dt TARGET_LAG = '1 minute' WAREHOUSE = iw_fallback"
            + " AS SELECT a FROM iw_t1");
        engine.execute("CREATE MATERIALIZED VIEW iw_mv AS SELECT a FROM iw_t1");
        engine.execute("CREATE VIEW iw_v AS SELECT a FROM iw_t1");
        final String missing = "REFUSED SQL compilation error: | Table 'TEST_DB.TEST_SCHEMA.";
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh ADD TABLES (iw_t1)");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1", shown("IW_WH", "tables"));
        // One already attached changes nothing (documented), and tables of any kind are attached.
        assertEngineAnswer(OK, "ALTER WAREHOUSE IF EXISTS iw_wh ADD TABLES (test_db.test_schema.iw_t1, iw_t2, iw_dt,"
            + " iw_mv)");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1,TEST_DB.TEST_SCHEMA.IW_T2,TEST_DB.TEST_SCHEMA.IW_DT"
            + ",TEST_DB.TEST_SCHEMA.IW_MV", shown("IW_WH", "tables"));
        // A name that finds no table attaches nothing, not the tables written before it either.
        assertEngineAnswer(missing + "IW_NONE'" + UNAUTHORIZED + "TABLE TEST_DB.TEST_SCHEMA.IW_NONE.",
            "ALTER WAREHOUSE iw_wh DROP TABLES (iw_t1, iw_none)");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1,TEST_DB.TEST_SCHEMA.IW_T2,TEST_DB.TEST_SCHEMA.IW_DT"
            + ",TEST_DB.TEST_SCHEMA.IW_MV", shown("IW_WH", "tables"));
        // A view is no table to keep warm.
        assertEngineAnswer(missing + "IW_V'" + UNAUTHORIZED + "TABLE TEST_DB.TEST_SCHEMA.IW_V.",
            "ALTER WAREHOUSE iw_wh ADD TABLES (iw_v)");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh DROP TABLES (iw_t2, iw_dt)");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1,TEST_DB.TEST_SCHEMA.IW_MV", shown("IW_WH", "tables"));
        // One that is not attached changes nothing, and the tables themselves stay.
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh DROP TABLES (iw_t2)");
        assertEngineAnswer("0", "SELECT COUNT(*) FROM iw_t2");
        // A table dropped is attached no longer.
        engine.execute("DROP MATERIALIZED VIEW iw_mv");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1", shown("IW_WH", "tables"));
        // A table is attached to as many interactive warehouses as name it (documented).
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh2 TABLES (iw_t1)");
        assertEquals("TEST_DB.TEST_SCHEMA.IW_T1", shown("IW_WH2", "tables"));
        // Only an interactive warehouse holds tables.
        engine.execute("CREATE WAREHOUSE iw_std");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid operation ADD TABLES on warehouse 'IW_STD': it is"
            + " not an interactive warehouse.", "ALTER WAREHOUSE iw_std ADD TABLES (iw_t1)");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid operation DROP TABLES on warehouse 'IW_STD': it"
            + " is not an interactive warehouse.", "ALTER WAREHOUSE iw_std DROP TABLES (iw_t1)");
        assertEquals("null", shown("IW_STD", "tables"));
        assertEngineAnswer("REFUSED SQL compilation error: | Warehouse 'IW_NONE'" + UNAUTHORIZED
            + "WAREHOUSE IW_NONE.", "ALTER WAREHOUSE iw_none ADD TABLES (iw_t1)");
        assertEngineAnswer(OK, "ALTER WAREHOUSE IF EXISTS iw_none ADD TABLES (iw_t1)");
    }

    @Test
    public void aWarehouseHoldsAHundredTablesAtMost() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        final StringBuilder hundred = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            engine.execute("CREATE TABLE iw_many" + i + " (a INT)");
            hundred.append(i == 0 ? "" : ", ").append("iw_many").append(i);
        }
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh ADD TABLES (" + hundred + ")");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid operation ADD TABLES on warehouse 'IW_WH': an"
            + " interactive warehouse holds at most 100 tables.", "ALTER WAREHOUSE iw_wh ADD TABLES (iw_t1)");
        // One of the hundred named again is no new table.
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh ADD TABLES (iw_many7)");
    }

    @Test
    public void theFallbackWarehouseIsSetAndUnset() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh SET FALLBACK_WAREHOUSE = iw_fallback");
        assertEquals("IW_FALLBACK@WAREHOUSE", parameter("iw_wh", "FALLBACK_WAREHOUSE"));
        assertEngineAnswer("FALLBACK_WAREHOUSE|IW_FALLBACK||WAREHOUSE|If not null, the warehouse to use as a fallback"
            + " for statements that timed out|STRING", "SHOW PARAMETERS LIKE 'FALLBACK_WAREHOUSE' FOR WAREHOUSE iw_wh");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh UNSET FALLBACK_WAREHOUSE");
        assertEquals("@", parameter("iw_wh", "FALLBACK_WAREHOUSE"));
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh SET FALLBACK_WAREHOUSE = \"IW_FALLBACK\" COMMENT = 'c'");
        assertEquals("IW_FALLBACK@WAREHOUSE", parameter("iw_wh", "FALLBACK_WAREHOUSE"));
        assertEngineAnswer("REFUSED SQL compilation error: | Warehouse 'IW_NONE'" + UNAUTHORIZED + "WAREHOUSE IW_NONE.",
            "ALTER WAREHOUSE iw_wh SET FALLBACK_WAREHOUSE = iw_none");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value [IW_WH] for parameter 'FALLBACK_WAREHOUSE'",
            "ALTER WAREHOUSE iw_wh SET FALLBACK_WAREHOUSE = iw_wh");
        // A standard warehouse has none.
        final String invalid = "REFUSED SQL compilation error: | invalid property 'FALLBACK_WAREHOUSE' for 'WAREHOUSE'";
        assertEngineAnswer(invalid, "ALTER WAREHOUSE iw_fallback SET FALLBACK_WAREHOUSE = iw_fallback");
        assertEngineAnswer(invalid, "ALTER WAREHOUSE iw_fallback UNSET FALLBACK_WAREHOUSE");
        assertEngineAnswer(invalid, "CREATE WAREHOUSE iw_std FALLBACK_WAREHOUSE = iw_fallback");
        assertEquals("@", parameter("iw_fallback", "FALLBACK_WAREHOUSE"));
    }

    @Test
    public void alteringAnInteractiveWarehouse() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh SET AUTO_SUSPEND = 7200 AUTO_RESUME = TRUE MAX_CLUSTER_COUNT = 5"
            + " COMMENT = 'c' STATEMENT_TIMEOUT_IN_SECONDS = 3");
        assertEquals("7200|true|5|c", shown("IW_WH", "auto_suspend", "auto_resume", "max_cluster_count", "comment"));
        assertEquals("3@WAREHOUSE", parameter("iw_wh", "STATEMENT_TIMEOUT_IN_SECONDS"));
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh UNSET AUTO_SUSPEND, AUTO_RESUME, STATEMENT_TIMEOUT_IN_SECONDS");
        assertEquals("null|false", shown("IW_WH", "auto_suspend", "auto_resume"));
        assertEquals("5@", parameter("iw_wh", "STATEMENT_TIMEOUT_IN_SECONDS"));
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh SET AUTO_SUSPEND = NULL");
        // It is resized while it is suspended, and only then (documented).
        assertEngineAnswer("REFUSED Unable to perform warehouse operation.",
            "ALTER WAREHOUSE iw_wh SET WAREHOUSE_SIZE = 'SMALL'");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh SUSPEND");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh SET WAREHOUSE_SIZE = 'SMALL'");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh RESUME");
        assertEquals("STARTED|Small|INTERACTIVE", shown("IW_WH", "state", "size", "type"));
        // What it does not take at its creation it does not take later.
        final String invalid = "REFUSED SQL compilation error: | invalid property '";
        assertEngineAnswer(invalid + "WAREHOUSE_TYPE' for 'WAREHOUSE'",
            "ALTER WAREHOUSE iw_wh SET WAREHOUSE_TYPE = STANDARD");
        assertEngineAnswer(invalid + "WAREHOUSE_TYPE' for 'WAREHOUSE'", "ALTER WAREHOUSE iw_wh UNSET WAREHOUSE_TYPE");
        assertEngineAnswer(invalid + "SCALING_POLICY' for 'WAREHOUSE'", "ALTER WAREHOUSE iw_wh UNSET SCALING_POLICY");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid value '60' for property 'AUTO_SUSPEND'",
            "ALTER WAREHOUSE iw_wh SET AUTO_SUSPEND = 60");
        assertEngineAnswer("REFUSED SQL compilation error: | invalid type of property 'X6LARGE' for 'WAREHOUSE_SIZE'",
            "ALTER WAREHOUSE iw_wh SET WAREHOUSE_SIZE = X6LARGE");
        assertEquals("INTERACTIVE", shown("IW_WH", "type"));
        // A rename keeps what the warehouse is and holds.
        engine.execute("ALTER WAREHOUSE iw_wh ADD TABLES (iw_t1)");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_wh RENAME TO iw_wh2");
        assertEquals("INTERACTIVE|TEST_DB.TEST_SCHEMA.IW_T1", shown("IW_WH2", "type", "tables"));
    }

    @Test
    public void aStandardWarehouseTakesNullForItsAutomaticSuspension() {
        assertEngineAnswer("Warehouse IW_STD successfully created.", "CREATE WAREHOUSE iw_std AUTO_SUSPEND = NULL");
        assertEquals("STANDARD|null", shown("IW_STD", "type", "auto_suspend"));
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_std SET AUTO_SUSPEND = 60");
        assertEngineAnswer(OK, "ALTER WAREHOUSE iw_std SET AUTO_SUSPEND = NULL");
        assertEquals("null", shown("IW_STD", "auto_suspend"));
    }

    @Test
    public void whatASessionInAnInteractiveWarehouseRunsAndDoesNot() {
        engine.execute("CREATE PROCEDURE iw_proc() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'");
        engine.execute("INSERT INTO iw_t1 VALUES (1), (2)");
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        assertEngineAnswer("IW_WH", "SELECT CURRENT_WAREHOUSE()");
        // It reads tables of any kind, attached or not (documented).
        assertEngineAnswer("2", "SELECT COUNT(*) FROM iw_t1");
        // It calls no procedure and chains no statements (documented).
        assertEngineAnswer("REFUSED Unsupported feature 'CALL in an interactive warehouse'.", "CALL iw_proc()");
        assertEngineAnswer("REFUSED Unsupported feature '->> in an interactive warehouse'.",
            "SELECT 1 ->> SELECT 2");
        standInSessionWarehouse();
        assertEngineAnswer("1", "CALL iw_proc()");
        assertEngineAnswer("2", "SELECT 1 ->> SELECT 2");
    }

    @Test
    public void aStatementIsHeldToTheFiveSecondsUnlessTheFallbackWarehouseTakesItOver() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        final Warehouse warehouse = engine.getCatalog().getWarehouse("IW_WH");
        final QueryExecutor executor = engine.getExecutor();
        assertEquals(5L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        // Five is the most it holds, and zero, the longest timeout there is, is five here.
        engine.execute("ALTER WAREHOUSE iw_wh SET STATEMENT_TIMEOUT_IN_SECONDS = 60");
        assertEquals(5L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        engine.execute("ALTER WAREHOUSE iw_wh SET STATEMENT_TIMEOUT_IN_SECONDS = 0");
        assertEquals(5L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        engine.execute("ALTER WAREHOUSE iw_wh SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
        assertEquals(1L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        // The fallback warehouse runs the statement again under its own timeout (documented).
        engine.execute("ALTER WAREHOUSE iw_wh SET FALLBACK_WAREHOUSE = iw_fallback");
        assertEquals(172800L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        engine.execute("ALTER WAREHOUSE iw_fallback SET STATEMENT_TIMEOUT_IN_SECONDS = 7");
        assertEquals(7L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        // One that is suspended and does not resume by itself takes no statement (documented).
        engine.execute("ALTER WAREHOUSE iw_fallback SET AUTO_RESUME = FALSE");
        assertEquals(7L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
        engine.execute("ALTER WAREHOUSE iw_fallback SUSPEND");
        assertEquals(1L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, executor));
    }

    @Test
    public void aStatementThatOutlivesTheTimeoutIsCanceled() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh STATEMENT_TIMEOUT_IN_SECONDS = 1");
        assertEngineAnswer("REFUSED Statement reached its statement or warehouse timeout of 1 second(s) and was"
            + " canceled.", "SELECT SYSTEM$WAIT(3600)");
        engine.execute("ALTER WAREHOUSE iw_wh SET FALLBACK_WAREHOUSE = iw_fallback");
        assertEngineAnswer("waited 2 seconds", "SELECT SYSTEM$WAIT(2)");
        standInSessionWarehouse();
    }

    @Test
    public void aConfigurationThatOnlyReportsTheTimeoutCancelsNothing() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_INTERACTIVE_STATEMENT_TIMEOUT, "report");
        final DatabaseEngine reporting = new DatabaseEngine(config);
        try {
            reporting.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
            final Warehouse warehouse = reporting.getCatalog().getWarehouse("IW_WH");
            assertEquals(5, warehouse.getStatementTimeoutSeconds());
            assertEquals(0L, InteractiveWarehouses.statementTimeoutSeconds(warehouse, reporting.getExecutor()));
        } finally {
            reporting.shutdown();
        }
    }

    @Test
    public void aRefusedResizeCarriesItsDocumentedCode() {
        engine.execute("CREATE INTERACTIVE WAREHOUSE iw_wh");
        assertEngineAnswer("90094|Unable to perform warehouse operation.", """
            BEGIN
              ALTER WAREHOUSE iw_wh SET WAREHOUSE_SIZE = 'LARGE';
              RETURN 'resized';
            EXCEPTION
              WHEN OTHER THEN
                RETURN SQLCODE || '|' || SQLERRM;
            END""");
    }

    @Test
    public void theWordsStayNames() {
        assertEngineAnswer("Table INTERACTIVE successfully created.",
            "CREATE TABLE interactive (interactive INT, tables INT, fallback_warehouse INT)");
        assertEngineAnswer("1", "INSERT INTO interactive (interactive, tables, fallback_warehouse)"
            + " VALUES (1, 2, 3)");
        assertEngineAnswer("1|2|3", "SELECT interactive, tables, fallback_warehouse FROM interactive interactive");
        assertEngineAnswer("6", "SELECT interactive.interactive + tables + fallback_warehouse AS interactive"
            + " FROM interactive");
        assertEngineAnswer("Warehouse INTERACTIVE successfully created.", "CREATE WAREHOUSE interactive");
        assertEngineAnswer("Warehouse TABLES successfully created.", "CREATE WAREHOUSE tables");
        assertEngineAnswer(OK, "ALTER WAREHOUSE interactive SET COMMENT = 'a standard one'");
        assertEquals("STANDARD|a standard one", shown("INTERACTIVE", "type", "comment"));
        assertEngineAnswer(CREATED, "CREATE INTERACTIVE WAREHOUSE iw_wh TABLES (interactive)"
            + " FALLBACK_WAREHOUSE = interactive");
        assertEquals("TEST_DB.TEST_SCHEMA.INTERACTIVE", shown("IW_WH", "tables"));
        assertEquals("INTERACTIVE@WAREHOUSE", parameter("iw_wh", "FALLBACK_WAREHOUSE"));
        assertEngineAnswer("View IW_NAMES successfully created.", "CREATE VIEW iw_names AS SELECT interactive AS warehouse, tables AS \"table\""
            + " FROM interactive");
        assertEngineAnswer("1|2", "SELECT * FROM iw_names");
    }
}
