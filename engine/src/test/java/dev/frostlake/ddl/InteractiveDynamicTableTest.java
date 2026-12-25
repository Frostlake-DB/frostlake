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

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Interactive tables that refresh themselves, as documented: CREATE INTERACTIVE TABLE with a TARGET_LAG and the
 * standard warehouse that refreshes it, and for the first refresh an INITIALIZATION_WAREHOUSE. Such a table is
 * refreshed as it is created, on its lag, and by ALTER INTERACTIVE TABLE … REFRESH; it is listed, read, dropped and
 * restored as an interactive table, and is no source of a dynamic table or a stream. No account ran these statements:
 * every answer is the engine's own, held to the documentation.
 */
public class InteractiveDynamicTableTest extends MeasuredCellsTestSupport {

    private static final String OK = "Statement executed successfully.";
    private static final String CREATED = "Table IDT successfully created.";
    private static final String CREATE = "CREATE INTERACTIVE TABLE idt CLUSTER BY (id) TARGET_LAG = '20 minutes'"
        + " WAREHOUSE = idt_wh ";
    private static final String QUERY = "AS SELECT id, region FROM idt_source";
    private static final String REFUSED = "REFUSED SQL compilation error: | ";

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the statements here are held to the documentation alone");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        for (final String statement : new String[] {
            "CREATE OR REPLACE WAREHOUSE idt_wh", "CREATE OR REPLACE WAREHOUSE idt_first",
            "CREATE OR REPLACE INTERACTIVE WAREHOUSE idt_iw", "USE WAREHOUSE idt_wh",
            "CREATE TABLE idt_source (id INT, region VARCHAR)", "INSERT INTO idt_source VALUES (1, 'eu'), (2, 'us')"}) {
            engine.execute(statement);
        }
    }

    @AfterEach
    public void dropTheWarehouses() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("USE WAREHOUSE COMPUTE_WH");
        for (final String name : new String[] {"idt_wh", "idt_first", "idt_iw"}) {
            engine.execute("DROP WAREHOUSE IF EXISTS " + name);
        }
    }

    @Test
    public void itIsFilledAsItIsCreatedAndRefreshedByHand() {
        assertEngineAnswer(CREATED, CREATE + "INITIALIZATION_WAREHOUSE = idt_first COMMENT = 'served' " + QUERY);
        assertEngineAnswer("1|eu ;; 2|us", "SELECT * FROM idt ORDER BY id");
        engine.execute("INSERT INTO idt_source VALUES (3, 'ap')");
        assertEngineAnswer("1|eu ;; 2|us", "SELECT * FROM idt ORDER BY id");
        assertEngineAnswer("TEST_DB.TEST_SCHEMA.IDT|{\"insertedRows\":1,\"copiedRows\":0,\"deletedRows\":0}|1",
            "ALTER INTERACTIVE TABLE idt REFRESH ->> SELECT \"dt_name\", \"statistics\", \"refreshed_dt_count\" FROM $1");
        assertEngineAnswer("1|eu ;; 2|us ;; 3|ap", "SELECT * FROM idt ORDER BY id");
        // The text is a dynamic table's, and the warehouse of the first refresh reads empty after it (documented).
        assertEngineListing("<TIME>|IDT|TEST_DB|TEST_SCHEMA|(id)|3|0|SYSADMIN|20 minutes|IDT_WH|served|CREATE DYNAMIC"
            + " TABLE idt CLUSTER BY (id) COMMENT = 'served' lag = '20 minutes' refresh_mode = 'AUTO' initialize ="
            + " 'ON_CREATE' warehouse = IDT_WH AS SELECT id, region FROM idt_source|ACTIVE|ROLE||SUCCEEDED|<TIME>",
            "SHOW INTERACTIVE TABLES");
        // Its refreshes are told by the dynamic tables' history (documented).
        assertEngineAnswer("MANUAL|SUCCEEDED|IDT_WH ;; CREATION|SUCCEEDED|IDT_WH", "SELECT refresh_trigger, state,"
            + " warehouse FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'IDT'))"
            + " ORDER BY refresh_start_time DESC");
    }

    @Test
    public void theScheduleRefreshesItUnlessItIsSuspended() {
        engine.execute(CREATE + QUERY);
        engine.execute("INSERT INTO idt_source VALUES (3, 'ap')");
        engine.getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofMinutes(5)));
        assertEngineAnswer("2", "SELECT COUNT(*) FROM idt");
        assertEngineAnswer(OK, "ALTER INTERACTIVE TABLE idt SUSPEND");
        assertEngineAnswer("SUSPENDED", "SHOW INTERACTIVE TABLES ->> SELECT \"scheduling_state\" FROM $1");
        engine.getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(1)));
        assertEngineAnswer("2", "SELECT COUNT(*) FROM idt");
        assertEngineAnswer(OK, "ALTER INTERACTIVE TABLE IF EXISTS idt RESUME");
        assertEngineAnswer("ACTIVE", "SHOW INTERACTIVE TABLES ->> SELECT \"scheduling_state\" FROM $1");
        engine.getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(1)));
        assertEngineAnswer("3", "SELECT COUNT(*) FROM idt");
    }

    @Test
    public void whatItIsWrittenWith() {
        assertEngineAnswer(REFUSED + "Missing option(s): [WAREHOUSE]",
            "CREATE INTERACTIVE TABLE idt CLUSTER BY (id) TARGET_LAG = '5 minutes' " + QUERY);
        assertEngineAnswer("REFUSED Warehouse 'IDT_NONE' does not exist.", "CREATE INTERACTIVE TABLE idt CLUSTER BY"
            + " (id) TARGET_LAG = '5 minutes' WAREHOUSE = idt_none " + QUERY);
        final String standard = REFUSED + "Invalid operation CREATE INTERACTIVE TABLE: an interactive table is"
            + " refreshed with a standard warehouse, not an interactive warehouse.";
        assertEngineAnswer(standard, "CREATE INTERACTIVE TABLE idt CLUSTER BY (id) TARGET_LAG = '5 minutes'"
            + " WAREHOUSE = idt_iw " + QUERY);
        assertEngineAnswer(standard, CREATE + "INITIALIZATION_WAREHOUSE = idt_iw " + QUERY);
        for (final String[] lag : new String[][] {{"DOWNSTREAM", "DOWNSTREAM"}, {"300", "300"}, {"'soon'", "soon"}}) {
            assertEngineAnswer(REFUSED + "invalid value [" + lag[1] + "] for parameter 'TARGET_LAG'", "CREATE"
                + " INTERACTIVE TABLE idt CLUSTER BY (id) TARGET_LAG = " + lag[0] + " WAREHOUSE = idt_wh " + QUERY);
        }
        assertEngineAnswer(REFUSED + "Invalid TARGET_LAG value '59 seconds'. Dynamic Tables do not support lag values"
            + " under 60 second(s).", "CREATE INTERACTIVE TABLE idt CLUSTER BY (id) TARGET_LAG = '59' WAREHOUSE ="
            + " idt_wh " + QUERY);
        assertEngineAnswer(REFUSED + "duplicate property 'WAREHOUSE';", CREATE + "WAREHOUSE = idt_wh " + QUERY);
        assertEngineAnswer(REFUSED + "invalid property 'INITIALIZE' for 'TABLE'", CREATE + "INITIALIZE = ON_CREATE "
            + QUERY);
        assertEngineAnswer(REFUSED + "Invalid operation CREATE INTERACTIVE TABLE: an interactive table requires a"
            + " CLUSTER BY clause.", "CREATE INTERACTIVE TABLE idt TARGET_LAG = '5 minutes' WAREHOUSE = idt_wh "
            + QUERY);
        // A key no column answers is refused before a refresh runs.
        assertRefusedHolding("invalid identifier 'NOSUCH'", "CREATE INTERACTIVE TABLE idt CLUSTER BY (nosuch)"
            + " TARGET_LAG = '5 minutes' WAREHOUSE = idt_wh " + QUERY);
        engine.execute("CREATE ROW ACCESS POLICY idt_rap AS (x INT) RETURNS BOOLEAN -> TRUE");
        assertEngineAnswer("REFUSED Unsupported feature 'ROW ACCESS POLICY of an interactive table with a"
            + " TARGET_LAG'.", CREATE + "ROW ACCESS POLICY idt_rap ON (id) " + QUERY);
        assertEngineAnswer("0", "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY())");
        assertEngineAnswer("", "SHOW INTERACTIVE TABLES");
        // A number with no unit is seconds, and a WAREHOUSE without a lag leaves the table static (documented).
        assertEngineAnswer(CREATED, "CREATE INTERACTIVE TABLE idt CLUSTER BY (id) TARGET_LAG = '90' WAREHOUSE ="
            + " \"IDT_WH\" " + QUERY);
        assertEngineAnswer("1 minute, 30 seconds", "SHOW INTERACTIVE TABLES ->> SELECT \"target_lag\" FROM $1");
        assertEngineAnswer("Table IDT_STATIC successfully created.", "CREATE INTERACTIVE TABLE idt_static CLUSTER BY"
            + " (id) WAREHOUSE = idt_wh " + QUERY);
        assertEngineAnswer("null|null", "SHOW INTERACTIVE TABLES LIKE 'IDT_STATIC' ->> SELECT \"target_lag\","
            + " \"refresh_warehouse\" FROM $1");
    }

    @Test
    public void itsColumnsMayBeNamedTypedAndMasked() {
        engine.execute("CREATE MASKING POLICY idt_mask AS (v VARCHAR) RETURNS VARCHAR -> '***'");
        assertEngineAnswer(CREATED, "CREATE INTERACTIVE TABLE idt (k NUMBER(5,0) COMMENT 'the key', area VARCHAR WITH"
            + " MASKING POLICY idt_mask) CLUSTER BY (k) TARGET_LAG = '5 minutes' WAREHOUSE = idt_wh " + QUERY);
        assertEngineAnswer("1|*** ;; 2|***", "SELECT * FROM idt ORDER BY k");
        assertEngineAnswer("K|NUMBER(5,0)|the key ;; AREA|VARCHAR(16777216)|null",
            "DESCRIBE TABLE idt ->> SELECT \"name\", \"type\", \"comment\" FROM $1");
        final String ddl = "create or replace INTERACTIVE TABLE IDT ( | \tK NUMBER(5,0) COMMENT 'the key', | \tAREA"
            + " VARCHAR(16777216) WITH MASKING POLICY TEST_DB.TEST_SCHEMA.IDT_MASK | ) cluster by (k) target_lag ="
            + " '5 minutes' warehouse = IDT_WH |  as SELECT id, region FROM idt_source;";
        assertEngineAnswer(ddl, "SELECT GET_DDL('TABLE', 'idt')");
        // What GET_DDL prints makes the table again.
        assertEquals(CREATED, answer(String.valueOf(engine.executeQuery("SELECT GET_DDL('TABLE', 'idt')").getRows()
            .get(0).getValue(0))));
        assertEngineAnswer(ddl, "SELECT GET_DDL('TABLE', 'idt')");
        assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE TABLE idt (k, area) CLUSTER BY (area) TARGET_LAG ="
            + " '5 minutes' WAREHOUSE = idt_wh " + QUERY);
        assertEngineAnswer("K ;; AREA", "DESCRIBE TABLE idt ->> SELECT \"name\" FROM $1");
    }

    @Test
    public void itIsListedAsAnInteractiveTable() {
        engine.execute(CREATE + QUERY);
        engine.execute("CREATE DYNAMIC TABLE idt_plain TARGET_LAG = '5 minutes' WAREHOUSE = idt_wh " + QUERY);
        assertEngineAnswer("IDT", "SHOW INTERACTIVE TABLES ->> SELECT \"name\" FROM $1");
        assertEngineAnswer("IDT_PLAIN", "SHOW DYNAMIC TABLES ->> SELECT \"name\" FROM $1");
        assertEngineAnswer("IDT|Y|Y ;; IDT_PLAIN|Y|N ;; IDT_SOURCE|N|N", "SHOW TABLES ->> SELECT \"name\","
            + " \"is_dynamic\", \"is_interactive\" FROM $1 ORDER BY 1");
        assertEngineAnswer("IDT|YES|YES ;; IDT_PLAIN|YES|NO", "SELECT table_name, is_dynamic, is_interactive FROM"
            + " information_schema.tables WHERE is_dynamic = 'YES' ORDER BY 1");
        assertEngineAnswer("REFUSED SQL compilation error: Object found is of type 'DYNAMIC_TABLE', not specified type"
            + " 'INTERACTIVE_TABLE'.", "ALTER INTERACTIVE TABLE idt_plain REFRESH");
        assertEngineAnswer("REFUSED SQL compilation error: Object found is of type 'INTERACTIVE_TABLE', not specified"
            + " type 'DYNAMIC_TABLE'.", "ALTER DYNAMIC TABLE idt REFRESH");
    }

    @Test
    public void whatItDoesNotTake() {
        engine.execute(CREATE + QUERY);
        final String tail = " on table 'IDT': it is an interactive table.";
        for (final String[] cell : new String[][] {
            {"INSERT", "INSERT INTO idt VALUES (4, 'ap')"}, {"UPDATE", "UPDATE idt SET region = 'x'"},
            {"DELETE", "DELETE FROM idt"}, {"MERGE", "MERGE INTO idt t USING idt_source s ON t.id = s.id WHEN MATCHED"
                + " THEN DELETE"}, {"ADD COLUMN", "ALTER TABLE idt ADD COLUMN extra INT"},
            {"DROP COLUMN", "ALTER TABLE idt DROP COLUMN region"}, {"CREATE STREAM", "CREATE STREAM idt_s ON TABLE idt"},
            {"CREATE STREAM", "CREATE STREAM idt_s ON DYNAMIC TABLE idt"},
        }) {
            assertEngineAnswer(REFUSED + "Invalid operation " + cell[0] + tail, cell[1]);
        }
        // Its rows are its refresh's, so not even an overwrite writes them.
        assertEngineAnswer("REFUSED SQL Compilation error: Invalid Operation INSERT on Dynamic Table",
            "INSERT OVERWRITE INTO idt VALUES (4, 'ap')");
        assertEngineAnswer("REFUSED SQL compilation error: Object found is of type 'INTERACTIVE_TABLE', not specified"
            + " type 'DYNAMIC_TABLE'.", "CREATE DYNAMIC TABLE idt_c CLONE idt");
    }

    @Test
    public void aDynamicTableReadsNoInteractiveTable() {
        engine.execute(CREATE + QUERY);
        engine.execute("CREATE INTERACTIVE TABLE idt_static CLUSTER BY (id) " + QUERY);
        engine.execute("CREATE VIEW idt_view AS SELECT * FROM idt_static");
        final String dynamic = "CREATE DYNAMIC TABLE idt_over TARGET_LAG = '5 minutes' WAREHOUSE = idt_wh AS SELECT *"
            + " FROM ";
        for (final String[] cell : new String[][] {{"idt", "IDT"}, {"idt_static", "IDT_STATIC"},
            {"idt_view", "IDT_STATIC"}, {"idt_source JOIN idt USING (id)", "IDT"}}) {
            assertEngineAnswer(REFUSED + "Invalid operation CREATE DYNAMIC TABLE on table '" + cell[1]
                + "': it is an interactive table.", dynamic + cell[0]);
        }
        assertEngineAnswer("Dynamic table IDT_OVER successfully created.", dynamic + "idt_source");
    }

    @Test
    public void itTakesTheNameOfAnInteractiveTableOfEitherKind() {
        engine.execute(CREATE + QUERY);
        final String kept = "SHOW INTERACTIVE TABLES ->> SELECT \"name\", \"target_lag\" FROM $1";
        assertEngineAnswer(REFUSED + "Object 'IDT' already exists.", CREATE + QUERY);
        assertEngineAnswer(REFUSED + "Object 'IDT' already exists.", "CREATE INTERACTIVE TABLE idt CLUSTER BY (id) "
            + QUERY);
        assertEngineAnswer("IDT already exists, statement succeeded.",
            CREATE.replace("TABLE idt", "TABLE IF NOT EXISTS idt") + QUERY);
        assertEngineAnswer("IDT already exists, statement succeeded.",
            "CREATE INTERACTIVE TABLE IF NOT EXISTS idt CLUSTER BY (id) " + QUERY);
        for (final String other : new String[] {"CREATE OR REPLACE TABLE idt (a INT)", "CREATE VIEW idt AS SELECT 1 AS a",
            "CREATE OR REPLACE DYNAMIC TABLE idt TARGET_LAG = '5 minutes' WAREHOUSE = idt_wh " + QUERY}) {
            assertEngineAnswer(REFUSED + "Object 'IDT' already exists as INTERACTIVE_TABLE", other);
        }
        // A replacement whose query fails leaves the table as it was.
        assertRefusedHolding("Division by zero", CREATE.replace("CREATE", "CREATE OR REPLACE")
            + "AS SELECT 1 / (id - 1) AS id FROM idt_source");
        assertEngineAnswer("IDT|20 minutes", kept);
        assertEngineAnswer(CREATED, "CREATE OR REPLACE INTERACTIVE TABLE idt CLUSTER BY (id) " + QUERY);
        assertEngineAnswer("IDT|null", kept);
        assertEngineAnswer(CREATED, CREATE.replace("CREATE", "CREATE OR REPLACE") + QUERY);
        assertEngineAnswer("IDT|20 minutes", kept);
        assertEngineAnswer("2", "SELECT COUNT(*) FROM idt");
    }

    @Test
    public void itIsRenamedDroppedAndRestoredAsATable() {
        engine.execute(CREATE + QUERY);
        assertEngineAnswer(OK, "ALTER TABLE idt RENAME TO idt_renamed");
        assertEngineAnswer("REFUSED SQL compilation error: Object found is of type 'INTERACTIVE_TABLE', not specified"
            + " type 'DYNAMIC_TABLE'.", "DROP DYNAMIC TABLE idt_renamed");
        assertEngineAnswer("IDT_RENAMED successfully dropped.", "DROP TABLE idt_renamed");
        assertEngineAnswer("", "SHOW INTERACTIVE TABLES");
        assertEngineAnswer("REFUSED Dynamic_table IDT_RENAMED did not exist or was purged.",
            "UNDROP DYNAMIC TABLE idt_renamed");
        assertEngineAnswer("Table IDT_RENAMED successfully restored.", "UNDROP TABLE idt_renamed");
        engine.execute("INSERT INTO idt_source VALUES (3, 'ap')");
        engine.execute("ALTER INTERACTIVE TABLE idt_renamed REFRESH");
        assertEngineAnswer("3", "SELECT COUNT(*) FROM idt_renamed");
        // Of two dropped tables of a name the one dropped last comes back.
        engine.execute("DROP TABLE idt_renamed");
        engine.execute("CREATE TABLE idt_renamed (a INT)");
        engine.execute("DROP TABLE idt_renamed");
        assertEngineAnswer("Table IDT_RENAMED successfully restored.", "UNDROP TABLE idt_renamed");
        assertEngineAnswer("A", "DESCRIBE TABLE idt_renamed ->> SELECT \"name\" FROM $1");
    }

    @Test
    public void aStaticOneIsPrintedAsAnInteractiveTable() {
        engine.execute("CREATE INTERACTIVE TABLE idt CLUSTER BY (id) " + QUERY);
        assertEngineAnswer("create or replace INTERACTIVE TABLE IDT cluster by (id)( | \tID NUMBER(38,0), | \tREGION"
            + " VARCHAR(16777216) | );", "SELECT GET_DDL('TABLE', 'idt')");
    }
}
