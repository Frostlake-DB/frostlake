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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A CREATE OR REPLACE swaps two objects in one step: a statement that is refused, for whatever its new object is
 * refused, leaves the old one as it was, its rows, definition and state.
 */
public class RefusedReplacementKeepsObjectTest extends MeasuredCellsTestSupport {

    @Test
    public void aTableKeepsItsRows() {
        engine.execute("CREATE TABLE rt (a INT, b VARCHAR) COMMENT = 'old'");
        engine.execute("INSERT INTO rt VALUES (1, 'x'), (2, 'y')");
        engine.execute("CREATE TABLE rt_src (a INT PRIMARY KEY)");
        final String[][] refused = {
            {"CREATE OR REPLACE TABLE rt (a INT, a INT)", "REFUSED SQL compilation error: | duplicate column name 'A'"},
            {"CREATE OR REPLACE TABLE rt (a INT) WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | Tag "
                + "'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE TABLE rt (a INT WITH MASKING POLICY no_policy)", "REFUSED SQL compilation error: | "
                + "Masking policy 'TEST_DB.TEST_SCHEMA.NO_POLICY' does not exist or not authorized. Your primary "
                + "role <ROLE> must have at least one privilege granted on POLICY TEST_DB.TEST_SCHEMA.NO_POLICY."},
            {"CREATE OR REPLACE TABLE rt (a INT) WITH ROW ACCESS POLICY no_policy ON (a)", "REFUSED SQL "
                + "compilation error: | Row access policy 'TEST_DB.TEST_SCHEMA.NO_POLICY' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on POLICY "
                + "TEST_DB.TEST_SCHEMA.NO_POLICY."},
            {"CREATE OR REPLACE TABLE rt (a INT REFERENCES no_parent (a))", "REFUSED SQL compilation error: | "
                + "Table 'TEST_DB.TEST_SCHEMA.NO_PARENT' does not exist or not authorized. Your primary role "
                + "<ROLE> must have at least one privilege granted on TABLE TEST_DB.TEST_SCHEMA.NO_PARENT."},
            {"CREATE OR REPLACE TABLE rt (a INT) CLUSTER BY (no_column)", "REFUSED SQL compilation error: error "
                + "line 1 at position 47 | invalid identifier 'NO_COLUMN'"},
            {"CREATE OR REPLACE TABLE rt (a INT) DATA_RETENTION_TIME_IN_DAYS = -1", "REFUSED SQL compilation "
                + "error: | invalid value [-1] for parameter 'DATA_RETENTION_TIME_IN_DAYS'"},
            {"CREATE OR REPLACE TABLE rt (a INT DEFAULT no_function())", "REFUSED SQL compilation error: | Unknown "
                + "function NO_FUNCTION."},
            {"CREATE OR REPLACE TABLE rt (a NUMBER(2, 0)) AS SELECT 1000", "REFUSED DML operation to table "
                + "TEST_DB.TEST_SCHEMA.RT failed on column A with error: Number out of representable range: type "
                + "FIXED[SB2](2,0){nullable}, value 1000"},
            {"CREATE OR REPLACE TABLE rt (a INT NOT NULL) AS SELECT NULL::INT", "REFUSED NULL result in a "
                + "non-nullable column"},
            {"CREATE OR REPLACE TABLE rt (a INT) AS SELECT v::VARCHAR FROM VALUES ('1'), ('x') t(v)", "REFUSED DML "
                + "operation to table TEST_DB.TEST_SCHEMA.RT failed on column A with error: Numeric value 'x' is "
                + "not recognized"},
            {"CREATE OR REPLACE TABLE rt AS SELECT 1 / 0 AS a", "REFUSED DML operation to table "
                + "TEST_DB.TEST_SCHEMA.RT failed on column A with error: Division by zero"},
            {"CREATE OR REPLACE TABLE rt AS SELECT a FROM no_table", "REFUSED SQL compilation error: | Object "
                + "'NO_TABLE' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TABLE NO_TABLE."},
            {"CREATE OR REPLACE TABLE rt LIKE no_table", "REFUSED SQL compilation error: | Object 'NO_TABLE' does "
                + "not exist or not authorized. Your primary role <ROLE> must have at least one privilege granted "
                + "on TABLE NO_TABLE."},
            {"CREATE OR REPLACE TABLE rt CLONE no_table", "REFUSED SQL compilation error: | Object 'NO_TABLE' does "
                + "not exist or not authorized. Your primary role <ROLE> must have at least one privilege granted "
                + "on TABLE NO_TABLE."},
            {"CREATE OR REPLACE TABLE rt CLONE rt_src AT (OFFSET => -864000)", "REFUSED Time travel data is not "
                + "available for table RT_SRC. The requested time is either beyond the allowed time travel period "
                + "or before the object creation time."},
            {"CREATE OR REPLACE TABLE rt LIKE rt_src WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | "
                + "Tag 'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE TABLE rt CLONE rt_src WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | "
                + "Tag 'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
        };
        for (final String[] cell : refused) {
            assertAnswer(cell[1], cell[0]);
            assertAnswer("1|x ;; 2|y", "SELECT a, b FROM rt ORDER BY a");
        }
        engine.execute("SHOW TABLES HISTORY LIKE 'RT'");
        assertAnswer("RT|true|old", "SELECT \"name\", \"dropped_on\" IS NULL, \"comment\" FROM "
            + "TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
    }

    @Test
    public void aRefusedReplacementKeepsWhatHangsOnTheTable() {
        engine.execute("CREATE TABLE rh (a INT PRIMARY KEY)");
        engine.execute("CREATE TABLE rh_child (a INT, CONSTRAINT rh_fk FOREIGN KEY (a) REFERENCES rh (a))");
        engine.execute("CREATE STREAM rh_stream ON TABLE rh");
        engine.execute("CREATE ROLE rh_role");
        engine.execute("GRANT SELECT ON TABLE rh TO ROLE rh_role");
        engine.execute("INSERT INTO rh VALUES (7)");
        assertAnswer("REFUSED DML operation to table TEST_DB.TEST_SCHEMA.RH failed on column A with error: Number "
            + "out of representable range: type FIXED[SB2](2,0){nullable}, value 1000", "CREATE OR REPLACE TABLE "
            + "rh (a NUMBER(2, 0)) COPY GRANTS AS SELECT 1000");
        assertAnswer("7|INSERT", "SELECT a, METADATA$ACTION FROM rh_stream");
        engine.execute("SHOW IMPORTED KEYS IN TABLE rh_child");
        assertAnswer("RH_FK", "SELECT \"fk_name\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
        engine.execute("SHOW GRANTS TO ROLE rh_role");
        assertAnswer("SELECT", "SELECT \"privilege\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
    }

    @Test
    public void aRefusedCreateTableAsSelectLeavesNoTable() {
        assertAnswer("REFUSED DML operation to table TEST_DB.TEST_SCHEMA.RN failed on column A with error: Number "
            + "out of representable range: type FIXED[SB2](2,0){nullable}, value 1000", "CREATE TABLE rn (a "
            + "NUMBER(2, 0)) AS SELECT 1000");
        assertAnswer("REFUSED SQL compilation error: | Object 'RN' does not exist or not authorized. Your primary "
            + "role <ROLE> must have at least one privilege granted on TABLE RN.", "SELECT * FROM rn");
        assertAnswer("REFUSED DML operation to table TEST_DB.TEST_SCHEMA.RN failed on column A with error: Number "
            + "out of representable range: type FIXED[SB2](2,0){nullable}, value 1000", "CREATE TEMPORARY TABLE rn "
            + "(a NUMBER(2, 0)) AS SELECT 1000");
        assertAnswer("REFUSED SQL compilation error: | Object 'RN' does not exist or not authorized. Your primary "
            + "role <ROLE> must have at least one privilege granted on TABLE RN.", "SELECT * FROM rn");
        assertAnswer("Table RN successfully created.", "CREATE TABLE rn (a INT) AS SELECT 5");
        assertAnswer("REFUSED DML operation to table TEST_DB.TEST_SCHEMA.RN failed on column A with error: Number "
            + "out of representable range: type FIXED[SB2](2,0){nullable}, value 1000", "CREATE TEMPORARY TABLE rn "
            + "(a NUMBER(2, 0)) AS SELECT 1000");
        assertAnswer("5", "SELECT * FROM rn");
    }

    @Test
    public void aSchemaKeepsItsObjects() {
        engine.execute("CREATE SCHEMA rs COMMENT = 'old'");
        engine.execute("CREATE TABLE rs.t (a INT)");
        engine.execute("INSERT INTO rs.t VALUES (1)");
        engine.execute("CREATE SCHEMA rs_src");
        engine.execute("USE SCHEMA test_schema");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE SCHEMA rs DATA_RETENTION_TIME_IN_DAYS = -1", "REFUSED SQL compilation error: | "
                + "invalid value [-1] for parameter 'DATA_RETENTION_TIME_IN_DAYS'"},
            {"CREATE OR REPLACE SCHEMA rs DATA_RETENTION_TIME_IN_DAYS = 91", "REFUSED SQL compilation error: | "
                + "Exceeds maximum allowable retention time (90 day(s))."},
            {"CREATE OR REPLACE TRANSIENT SCHEMA rs DATA_RETENTION_TIME_IN_DAYS = 2", "REFUSED SQL compilation "
                + "error: | invalid value [2] for parameter 'DATA_RETENTION_TIME_IN_DAYS'"},
            {"CREATE OR REPLACE SCHEMA rs WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | Tag 'NO_TAG' "
                + "does not exist or not authorized. Your primary role <ROLE> must have at least one privilege "
                + "granted on TAG NO_TAG."},
            {"CREATE OR REPLACE SCHEMA rs CLONE no_schema", "REFUSED SQL compilation error: | Schema "
                + "'TEST_DB.NO_SCHEMA' does not exist or not authorized. Your primary role <ROLE> must have USAGE "
                + "or any other privilege granted on SCHEMA TEST_DB.NO_SCHEMA."},
            {"CREATE OR REPLACE SCHEMA rs CLONE rs_src WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | "
                + "Tag 'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE SCHEMA rs CLONE rs_src AT (OFFSET => -864000)", "REFUSED Time travel data is not "
                + "available for schema RS_SRC. The requested time is either beyond the allowed time travel period "
                + "or before the object creation time."},
        }, "SELECT a FROM rs.t", "1");
        engine.execute("SHOW SCHEMAS HISTORY LIKE 'RS'");
        assertAnswer("RS|true|old", "SELECT \"name\", \"dropped_on\" IS NULL, \"comment\" FROM "
            + "TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
    }

    @Test
    public void aDatabaseKeepsItsObjects() {
        engine.execute("CREATE DATABASE rd COMMENT = 'old'");
        engine.execute("CREATE TABLE rd.public.t (a INT)");
        engine.execute("INSERT INTO rd.public.t VALUES (1)");
        engine.execute("USE SCHEMA test_db.test_schema");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE DATABASE rd DATA_RETENTION_TIME_IN_DAYS = -1", "REFUSED SQL compilation error: | "
                + "invalid value [-1] for parameter 'DATA_RETENTION_TIME_IN_DAYS'"},
            {"CREATE OR REPLACE DATABASE rd DATA_RETENTION_TIME_IN_DAYS = 91", "REFUSED SQL compilation error: | "
                + "Exceeds maximum allowable retention time (90 day(s))."},
            {"CREATE OR REPLACE TRANSIENT DATABASE rd DATA_RETENTION_TIME_IN_DAYS = 2", "REFUSED SQL compilation "
                + "error: | invalid value [2] for parameter 'DATA_RETENTION_TIME_IN_DAYS'"},
            {"CREATE OR REPLACE DATABASE rd WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | Tag "
                + "'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE DATABASE rd CLONE no_database", "REFUSED SQL compilation error: | Database "
                + "'NO_DATABASE' does not exist or not authorized. Your primary role <ROLE> must have USAGE or any "
                + "other privilege granted on DATABASE NO_DATABASE."},
            {"CREATE OR REPLACE DATABASE rd CLONE test_db WITH TAG (no_tag = 'x')", "REFUSED SQL compilation "
                + "error: | Tag 'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at "
                + "least one privilege granted on TAG NO_TAG."},
        }, "SELECT a FROM rd.public.t", "1");
        assertAnswer("TEST_DB|TEST_SCHEMA", "SELECT CURRENT_DATABASE(), CURRENT_SCHEMA()");
        engine.execute("SHOW DATABASES HISTORY LIKE 'RD'");
        assertAnswer("RD|true|old", "SELECT \"name\", \"dropped_on\" IS NULL, \"comment\" FROM "
            + "TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
        engine.execute("DROP DATABASE rd");
    }

    @Test
    public void aContainerIsReplacedByItsOwnClone() {
        engine.execute("CREATE SCHEMA rc");
        engine.execute("CREATE TABLE rc.t (a INT)");
        engine.execute("INSERT INTO rc.t VALUES (1), (2)");
        assertAnswer("Schema RC successfully created.", "CREATE OR REPLACE SCHEMA rc CLONE rc");
        assertAnswer("1 ;; 2", "SELECT a FROM rc.t ORDER BY a");
        engine.execute("CREATE DATABASE rcd");
        engine.execute("CREATE TABLE rcd.public.t (a INT)");
        engine.execute("INSERT INTO rcd.public.t VALUES (3)");
        assertAnswer("Database RCD successfully created.", "CREATE OR REPLACE DATABASE rcd CLONE rcd");
        assertAnswer("3", "SELECT a FROM rcd.public.t");
        engine.execute("INSERT INTO rcd.public.t VALUES (4)");
        // The version replaced comes back with what it held.
        engine.execute("ALTER DATABASE rcd RENAME TO rcd_new");
        engine.execute("UNDROP DATABASE rcd");
        assertAnswer("3", "SELECT a FROM rcd.public.t");
        assertAnswer("3 ;; 4", "SELECT a FROM rcd_new.public.t ORDER BY a");
        engine.execute("DROP DATABASE rcd");
        engine.execute("DROP DATABASE rcd_new");
    }

    @Test
    public void aSchemaTaggedWithATagOfTheOneItReplacesIsMadeAndTheTagGoes() {
        engine.execute("CREATE SCHEMA rg");
        engine.execute("CREATE TAG rg.tg");
        assertAnswer("Schema RG successfully created.", "CREATE OR REPLACE SCHEMA rg WITH TAG (rg.tg = 'x')");
        assertEquals(0, engine.executeQuery("SHOW TAGS IN SCHEMA rg").getRows().size());
    }

    @Test
    public void aPipeKeepsItsDefinition() {
        engine.execute("CREATE TABLE rp_t (a INT)");
        engine.execute("CREATE STAGE rp_s");
        engine.execute("CREATE PIPE rp COMMENT = 'old' AS COPY INTO rp_t FROM @rp_s");
        assertShown("PIPES LIKE 'RP'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE PIPE rp AS COPY INTO no_table FROM @rp_s", "REFUSED SQL compilation error: | Table "
                + "'NO_TABLE' does not exist"},
            {"CREATE OR REPLACE PIPE rp AS COPY INTO rp_t FROM @no_stage", "REFUSED SQL compilation error: | Stage "
                + "'TEST_DB.TEST_SCHEMA.NO_STAGE' does not exist or not authorized. Your primary role <ROLE> must "
                + "have at least one privilege granted on STAGE TEST_DB.TEST_SCHEMA.NO_STAGE."},
            {"CREATE OR REPLACE PIPE rp ERROR_INTEGRATION = no_int AS COPY INTO rp_t FROM @rp_s", "REFUSED SQL "
                + "compilation error: | Integration 'NO_INT' does not exist or not authorized. Your primary role "
                + "<ROLE> must have at least one privilege granted on INTEGRATION NO_INT."},
        });
    }

    @Test
    public void aSequenceKeepsItsPlace() {
        engine.execute("CREATE SEQUENCE rq START = 10 INCREMENT = 5");
        assertAnswer("10", "SELECT rq.NEXTVAL");
        assertAnswer("REFUSED SQL compilation error: | invalid value '0' for property 'SEQUENCE_INCREMENT'",
            "CREATE OR REPLACE SEQUENCE rq INCREMENT = 0");
        assertAnswer("REFUSED SQL compilation error: | Sequence 'TEST_DB.TEST_SCHEMA.NO_SEQUENCE' does not exist "
            + "or not authorized. Your primary role <ROLE> must have at least one privilege granted on SEQUENCE "
            + "TEST_DB.TEST_SCHEMA.NO_SEQUENCE.", "CREATE OR REPLACE SEQUENCE rq CLONE no_sequence");
        assertAnswer("15", "SELECT rq.NEXTVAL");
    }

    @Test
    public void aWarehouseKeepsItsSize() {
        engine.execute("CREATE WAREHOUSE rw WAREHOUSE_SIZE = LARGE COMMENT = 'old'");
        assertShown("WAREHOUSES LIKE 'RW'", "\"size\", \"comment\"", "Large|old", new String[][] {
            {"CREATE OR REPLACE WAREHOUSE rw WAREHOUSE_SIZE = NO_SIZE", "REFUSED SQL compilation error: | invalid "
                + "type of property 'NO_SIZE' for 'WAREHOUSE_SIZE'"},
            {"CREATE OR REPLACE WAREHOUSE rw WAREHOUSE_TYPE = 'NO_TYPE'", "REFUSED SQL compilation error: | "
                + "invalid property 'NO_TYPE' for 'WAREHOUSE_TYPE'"},
        });
        assertAnswer("RW", "SELECT CURRENT_WAREHOUSE()");
        engine.execute("DROP WAREHOUSE rw");
    }

    @Test
    public void anEventTableKeepsItsComment() {
        engine.execute("CREATE EVENT TABLE re COMMENT = 'old'");
        assertShown("EVENT TABLES LIKE 'RE'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE EVENT TABLE re CLUSTER BY (no_column)", "REFUSED SQL compilation error: error line "
                + "1 at position 45 | invalid identifier 'NO_COLUMN'"},
            {"CREATE OR REPLACE EVENT TABLE re DATA_RETENTION_TIME_IN_DAYS = -1", "REFUSED SQL compilation error: "
                + "| invalid value [-1] for parameter 'DATA_RETENTION_TIME_IN_DAYS'"},
            {"CREATE OR REPLACE EVENT TABLE re WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | Tag "
                + "'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
        });
    }

    @Test
    public void anAlertKeepsItsState() {
        engine.execute("CREATE ALERT ra SCHEDULE = '60 MINUTE' COMMENT = 'old' IF (EXISTS (SELECT 1)) THEN SELECT 1");
        engine.execute("ALTER ALERT ra RESUME");
        assertShown("ALERTS LIKE 'RA'", "\"comment\", \"state\"", "old|started", new String[][] {
            {"CREATE OR REPLACE ALERT ra WITH TAG (no_tag = 'x') SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) "
                + "THEN SELECT 1", "REFUSED SQL compilation error: | Tag 'NO_TAG' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE ALERT ra WAREHOUSE = no_wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) "
                + "THEN SELECT 1", "REFUSED Nonexistent warehouse NO_WH was specified."},
        });
        engine.execute("DROP ALERT ra");
    }

    @Test
    public void policiesKeepTheirBodies() {
        engine.execute("CREATE JOIN POLICY rj AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => TRUE) "
            + "COMMENT = 'old'");
        assertShown("JOIN POLICIES LIKE 'RJ'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE JOIN POLICY rj AS () RETURNS JOIN_CONSTRAINT -> CASE WHEN EXISTS "
                + "(SELECT 1 LIMIT '1') THEN JOIN_CONSTRAINT(JOIN_REQUIRED => TRUE) END", "REFUSED Compilation of "
                + "SQL UDF failed: SQL compilation error: | syntax error line 1 at position 34 unexpected ''1''."},
        });
        engine.execute("CREATE AGGREGATION POLICY rag AS () RETURNS AGGREGATION_CONSTRAINT -> "
            + "AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 5) COMMENT = 'old'");
        assertShown("AGGREGATION POLICIES LIKE 'RAG'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE AGGREGATION POLICY rag AS () RETURNS AGGREGATION_CONSTRAINT -> "
                + "CASE WHEN EXISTS (SELECT 1 LIMIT '1') THEN AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 5) END",
                    "REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at "
                        + "position 34 unexpected ''1''."},
            {"CREATE OR REPLACE AGGREGATION POLICY rag AS () RETURNS AGGREGATION_CONSTRAINT -> CASE WHEN "
                + "SYSTEM$GET_TAG_ON_CURRENT_TABLE('x') = 'y' THEN NO_AGGREGATION_CONSTRAINT() ELSE "
                + "AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 5) END", "REFUSED Invalid "
                + "system$get_tag_on_current_table function invocation.It can only be invoked from a masking "
                + "policy/row access policy."},
        });
        engine.execute("CREATE PROJECTION POLICY rpr AS () RETURNS PROJECTION_CONSTRAINT -> "
            + "PROJECTION_CONSTRAINT(ALLOW => TRUE) COMMENT = 'old'");
        assertShown("PROJECTION POLICIES LIKE 'RPR'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE PROJECTION POLICY rpr AS () RETURNS PROJECTION_CONSTRAINT -> CASE WHEN "
                + "SYSTEM$GET_TAG_ON_CURRENT_TABLE('x') = 'y' THEN PROJECTION_CONSTRAINT(ALLOW => TRUE) END",
                    "REFUSED Invalid system$get_tag_on_current_table function invocation.It can only be invoked "
                        + "from a masking policy/row access policy."},
        });
        engine.execute("CREATE PRIVACY POLICY rpv AS () RETURNS PRIVACY_BUDGET -> NO_PRIVACY_POLICY() COMMENT = 'old'");
        assertShown("PRIVACY POLICIES LIKE 'RPV'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE PRIVACY POLICY rpv AS () RETURNS PRIVACY_BUDGET -> CASE WHEN EXISTS "
                + "(SELECT 1 LIMIT '1') THEN NO_PRIVACY_POLICY() END", "REFUSED Compilation of SQL UDF failed: SQL "
                + "compilation error: | syntax error line 1 at position 34 unexpected ''1''."},
        });
        engine.execute("CREATE MASKING POLICY rm AS (v VARCHAR) RETURNS VARCHAR -> v COMMENT = 'old'");
        assertShown("MASKING POLICIES LIKE 'RM'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE MASKING POLICY rm AS (v VARCHAR) RETURNS INT -> v", "REFUSED Declared return type "
                + "'NUMBER(38,0)' is incompatible with actual return type 'VARCHAR(134217728)'"},
            {"CREATE OR REPLACE MASKING POLICY rm AS (v VARCHAR) RETURNS VARCHAR -> no_column", "REFUSED SQL "
                + "compilation error: error line 1 at position 1 | invalid identifier 'NO_COLUMN'"},
        });
        engine.execute("CREATE ROW ACCESS POLICY rr AS (v INT) RETURNS BOOLEAN -> v > 0 COMMENT = 'old'");
        assertShown("ROW ACCESS POLICIES LIKE 'RR'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE ROW ACCESS POLICY rr AS (v INT) RETURNS VARCHAR -> 'x'", "REFUSED SQL compilation "
                + "error: Row access policy return type 'VARCHAR(134217728)' is not BOOLEAN."},
            {"CREATE OR REPLACE ROW ACCESS POLICY rr AS (v INT) RETURNS BOOLEAN -> no_column > 0", "REFUSED SQL "
                + "compilation error: error line 1 at position 1 | invalid identifier 'NO_COLUMN'"},
        });
    }

    @Test
    public void securityObjectsKeepTheirProperties() {
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("CREATE USER ru COMMENT = 'old'");
        assertShown("USERS LIKE 'RU'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE USER ru TYPE = NO_TYPE", "REFUSED SQL compilation error: | invalid value 'NO_TYPE' "
                + "for property 'TYPE'"},
            {"CREATE OR REPLACE USER ru RSA_PUBLIC_KEY = 'not a key'", "REFUSED SQL execution error: | New public "
                + "key rejected by current policy. Reason: 'Invalid Public key'"},
            {"CREATE OR REPLACE USER ru DAYS_TO_EXPIRY = 99999999999", "REFUSED SQL compilation error: | invalid "
                + "value [99999999999] for parameter 'DAYS_TO_EXPIRY'"},
            {"CREATE OR REPLACE USER ru NETWORK_POLICY = no_policy", "REFUSED Network policy NO_POLICY does not "
                + "exist or not authorized."},
        });
        engine.execute("CREATE NETWORK POLICY rnp ALLOWED_IP_LIST = ('10.0.0.1') COMMENT = 'old'");
        assertShown("NETWORK POLICIES LIKE 'RNP'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE NETWORK POLICY rnp ALLOWED_IP_LIST = ('not an address')", "REFUSED SQL compilation "
                + "error: | Not supported IPv4 format for values '[not an address]'.  Current support format is "
                + "single IPv4 address with or without CIDR."},
        });
        engine.execute("CREATE PASSWORD POLICY rpp COMMENT = 'old'");
        assertShown("PASSWORD POLICIES LIKE 'RPP'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE PASSWORD POLICY rpp PASSWORD_MIN_LENGTH = 1000", "REFUSED SQL compilation error: | "
                + "invalid value '1000' for property 'PASSWORD_MIN_LENGTH'"},
        });
        engine.execute("CREATE SESSION POLICY rsp COMMENT = 'old'");
        assertShown("SESSION POLICIES LIKE 'RSP'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE SESSION POLICY rsp SESSION_IDLE_TIMEOUT_MINS = 1", "REFUSED SQL compilation error: "
                + "| invalid value '1' for property 'SESSION_IDLE_TIMEOUT_MINS'"},
        });
        engine.execute("CREATE SECRET rsec TYPE = GENERIC_STRING SECRET_STRING = 's' COMMENT = 'old'");
        assertShown("SECRETS LIKE 'RSEC'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE SECRET rsec TYPE = NO_TYPE", "REFUSED SQL compilation error: | invalid value "
                + "'NO_TYPE' for property 'TYPE'"},
        });
        engine.execute("CREATE RESOURCE MONITOR rrm WITH CREDIT_QUOTA = 7");
        assertShown("RESOURCE MONITORS LIKE 'RRM'", "\"credit_quota\"", "7.00", new String[][] {
            {"CREATE OR REPLACE RESOURCE MONITOR rrm WITH FREQUENCY = NO_FREQUENCY", "REFUSED SQL compilation "
                + "error: | invalid value 'NO_FREQUENCY' for property 'FREQUENCY'"},
        });
        engine.execute("DROP RESOURCE MONITOR rrm");
        engine.execute("DROP NETWORK POLICY rnp");
        engine.execute("DROP USER ru");
    }

    @Test
    public void programmableObjectsKeepTheirDefinitions() {
        engine.execute("CREATE TABLE ro_t (a INT)");
        engine.execute("CREATE VIEW ro_v COMMENT = 'old' AS SELECT 1 AS a");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE VIEW ro_v AS SELECT no_column FROM ro_t", "REFUSED SQL compilation error: error "
                + "line 1 at position 38 | invalid identifier 'NO_COLUMN'"},
            {"CREATE OR REPLACE VIEW ro_v WITH TAG (no_tag = 'x') AS SELECT 2 AS a", "REFUSED SQL compilation "
                + "error: | Tag 'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at "
                + "least one privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE VIEW ro_v (a, b) AS SELECT 2", "REFUSED SQL compilation error: | Invalid column "
                + "definition list"},
        }, "SELECT a FROM ro_v", "1");
        engine.execute("CREATE MATERIALIZED VIEW ro_m AS SELECT COUNT(*) AS n FROM ro_t");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE MATERIALIZED VIEW ro_m AS SELECT no_column FROM ro_t", "REFUSED SQL compilation "
                + "error: error line 1 at position 51 | invalid identifier 'NO_COLUMN'"},
            {"CREATE OR REPLACE MATERIALIZED VIEW ro_m CLUSTER BY (no_column) AS SELECT a FROM ro_t", "REFUSED SQL "
                + "compilation error: error line 1 at position 53 | invalid identifier 'NO_COLUMN'"},
        }, "SELECT n FROM ro_m", "0");
        engine.execute("CREATE DYNAMIC TABLE ro_d TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH AS SELECT COUNT(*) "
            + "+ 1 AS a "
            + "FROM ro_t");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE DYNAMIC TABLE ro_d TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH AS SELECT no_column "
                + "FROM ro_t", "REFUSED SQL compilation error: error line 1 at position 92 | invalid identifier "
                + "'NO_COLUMN'"},
            {"CREATE OR REPLACE DYNAMIC TABLE ro_d TARGET_LAG = '1 second' WAREHOUSE = COMPUTE_WH AS SELECT a FROM "
                + "ro_t",
                "REFUSED SQL compilation error: | Invalid TARGET_LAG value '1 second'. Dynamic Tables do not "
                    + "support lag values under 60 second(s)."},
        }, "SELECT a FROM ro_d", "1");
        // The first refresh fails: the refusal names the instant it ran at.
        assertEquals("REFUSED SQL compilation error: Failed to refresh dynamic table with refresh_trigger INITIAL at "
            + "data_timestamp <MS> because of the error: SQL compilation error: Target table failed to refresh: "
            + "Division by zero", answer("CREATE OR REPLACE DYNAMIC TABLE ro_d TARGET_LAG = '1 hour' WAREHOUSE = "
            + "COMPUTE_WH AS SELECT 1 / COUNT(*) AS a FROM ro_t").replaceAll("data_timestamp \\d+",
            "data_timestamp <MS>"));
        assertAnswer("1", "SELECT a FROM ro_d");
        engine.execute("CREATE STREAM ro_s ON TABLE ro_t");
        engine.execute("INSERT INTO ro_t VALUES (1)");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE STREAM ro_s ON TABLE no_table", "REFUSED SQL compilation error: | Table 'NO_TABLE' "
                + "does not exist or not authorized. Your primary role <ROLE> must have at least one privilege "
                + "granted on TABLE NO_TABLE."},
            {"CREATE OR REPLACE STREAM ro_s WITH TAG (no_tag = 'x') ON TABLE ro_t", "REFUSED SQL compilation "
                + "error: | Tag 'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at "
                + "least one privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE STREAM ro_s ON TABLE ro_t AT (OFFSET => -864000)", "REFUSED Time travel data is "
                + "not available for table RO_T. The requested time is either beyond the allowed time travel "
                + "period or before the object creation time."},
        }, "SELECT a FROM ro_s", "1");
        engine.execute("CREATE FUNCTION ro_f() RETURNS INT AS '1'");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE FUNCTION ro_f() RETURNS INT AS 'no_column'", "REFUSED SQL compilation error: error "
                + "line 1 at position 1 | invalid identifier 'NO_COLUMN'"},
            {"CREATE OR REPLACE FUNCTION ro_f() RETURNS INT LANGUAGE NO_LANGUAGE AS '2'", "REFUSED SQL compilation "
                + "error: | Unknown function language: NO_LANGUAGE."},
        }, "SELECT ro_f()", "1");
        engine.execute("CREATE PROCEDURE ro_p() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'");
        assertRefusals(new String[][] {
            {"CREATE OR REPLACE PROCEDURE ro_p() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN; RETURN 1 +; END'",
                "REFUSED SQL compilation error: | syntax error line 1 at position 24 unexpected ';'."},
        }, "CALL ro_p()", "1");
        engine.execute("CREATE TASK ro_k SCHEDULE = '60 MINUTE' COMMENT = 'old' AS SELECT 1");
        assertShown("TASKS LIKE 'RO_K'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE TASK ro_k SCHEDULE = 'no schedule' AS SELECT 1", "REFUSED Invalid schedule was "
                + "specified. Please refer to the docs on what constitutes a valid schedule."},
            {"CREATE OR REPLACE TASK ro_k AFTER no_task AS SELECT 1", "REFUSED Invalid predecessor NO_TASK was "
                + "specified."},
            {"CREATE OR REPLACE TASK ro_k WITH TAG (no_tag = 'x') SCHEDULE = '60 MINUTE' AS SELECT 1", "REFUSED "
                + "SQL compilation error: | Tag 'NO_TAG' does not exist or not authorized. Your primary role "
                + "<ROLE> must have at least one privilege granted on TAG NO_TAG."},
        });
    }

    @Test
    public void otherSchemaObjectsKeepTheirDefinitions() {
        engine.execute("CREATE STAGE rl_s COMMENT = 'old'");
        assertShown("STAGES LIKE 'RL_S'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE STAGE rl_s FILE_FORMAT = (TYPE = NO_TYPE)", "REFUSED SQL compilation error: | "
                + "invalid value [NO_TYPE] for parameter 'TYPE'"},
            {"CREATE OR REPLACE STAGE rl_s WITH TAG (no_tag = 'x')", "REFUSED SQL compilation error: | Tag "
                + "'NO_TAG' does not exist or not authorized. Your primary role <ROLE> must have at least one "
                + "privilege granted on TAG NO_TAG."},
            {"CREATE OR REPLACE STAGE rl_s STORAGE_INTEGRATION = no_int URL = 's3://b/p'", "REFUSED SQL "
                + "compilation error: | Integration 'NO_INT' does not exist or not authorized. Your primary role "
                + "<ROLE> must have at least one privilege granted on INTEGRATION NO_INT."},
        });
        engine.execute("CREATE FILE FORMAT rl_f TYPE = CSV COMMENT = 'old'");
        assertShown("FILE FORMATS LIKE 'RL_F'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE FILE FORMAT rl_f TYPE = NO_TYPE", "REFUSED SQL compilation error: | invalid value "
                + "[NO_TYPE] for parameter 'TYPE'"},
            {"CREATE OR REPLACE FILE FORMAT rl_f TYPE = CSV SKIP_HEADER = -1", "REFUSED SQL compilation error: | "
                + "invalid value [-1] for parameter 'SKIP_HEADER'"},
        });
        engine.execute("CREATE TAG rl_t ALLOWED_VALUES 'a' COMMENT = 'old'");
        assertShown("TAGS LIKE 'RL_T'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE TAG rl_t PROPAGATE = NO_WAY", "REFUSED SQL compilation error: | invalid value "
                + "'NO_WAY' for property 'PROPAGATE'"},
        });
        engine.execute("CREATE TABLE rl_b (id VARCHAR, body VARCHAR)");
        engine.execute("CREATE CORTEX SEARCH SERVICE rl_c ON body WAREHOUSE = COMPUTE_WH TARGET_LAG = '1 hour' "
            + "COMMENT = 'old' AS SELECT id, body FROM rl_b");
        assertShown("CORTEX SEARCH SERVICES LIKE 'RL_C'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE CORTEX SEARCH SERVICE rl_c ON no_column WAREHOUSE = COMPUTE_WH TARGET_LAG = '1 hour' "
                + "AS SELECT id, body FROM rl_b", "REFUSED SQL compilation error: | invalid identifier 'NO_COLUMN'"},
            {"CREATE OR REPLACE CORTEX SEARCH SERVICE rl_c ON body WAREHOUSE = COMPUTE_WH TARGET_LAG = '1 hour' "
                + "AS SELECT id, body FROM no_table", "REFUSED SQL compilation error: | Object 'NO_TABLE' does not "
                + "exist or not authorized. Your primary role <ROLE> must have at least one privilege granted on "
                + "TABLE NO_TABLE."},
        });
        engine.execute("CREATE SEMANTIC VIEW rl_v TABLES (rl_b PRIMARY KEY (id)) METRICS (rl_b.n AS COUNT(id)) "
            + "COMMENT = 'old'");
        assertShown("SEMANTIC VIEWS LIKE 'RL_V'", "\"comment\"", "old", new String[][] {
            {"CREATE OR REPLACE SEMANTIC VIEW rl_v TABLES (no_table PRIMARY KEY (id)) METRICS (no_table.n AS "
                + "COUNT(id))", "REFUSED SQL compilation error: | Table 'NO_TABLE' does not exist or not "
                + "authorized. Your primary role <ROLE> must have at least one privilege granted on TABLE NO_TABLE."},
        });
    }

    @Test
    public void anObjectWhoseNewTagHasTwoValuesStays() {
        engine.execute("CREATE TAG two");
        engine.execute("CREATE TABLE tw_b (a INT, v VARCHAR)");
        engine.execute("CREATE STAGE tw_b_s");
        final String[][] kinds = {
            // the kind as SHOW lists it, the statement around the name, and after the tag clause
            {"TABLES", "TABLE tw (a INT)", ""},
            {"TABLES", "TABLE tw", " AS SELECT 1 AS a"},
            {"TABLES", "TABLE tw CLONE tw_b", ""},
            {"TABLES", "TABLE tw LIKE tw_b", ""},
            {"EVENT TABLES", "EVENT TABLE tw_e", ""},
            {"VIEWS", "VIEW tw_v", " AS SELECT 1 AS a"},
            {"STREAMS", "STREAM tw_s", " ON TABLE tw_b"},
            {"TASKS", "TASK tw_k", " SCHEDULE = '60 MINUTE' AS SELECT 1"},
            {"ALERTS", "ALERT tw_a", " SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1"},
            {"STAGES", "STAGE tw_st", ""},
            {"SCHEMAS", "SCHEMA tw_sc", ""},
            {"DATABASES", "DATABASE tw_db", ""},
        };
        final String clause = " WITH TAG (test_db.test_schema.two = 'a', test_db.test_schema.two = 'b')";
        for (final String[] kind : kinds) {
            final String[] words = kind[1].split(" ");
            String name = null;
            for (final String word : words) {
                if (name == null && word.startsWith("tw")) {
                    name = word;
                }
            }
            engine.execute("USE SCHEMA test_db.test_schema");
            engine.execute("CREATE OR REPLACE " + kind[1] + kind[2]);
            final String listing = "SELECT \"created_on\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))";
            engine.execute("SHOW " + kind[0] + " LIKE '" + name + "'");
            final String created = answer(listing);
            assertAnswer("REFUSED Same tag TWO with multiple values provided, values = a, b",
                "CREATE OR REPLACE " + kind[1] + clause + kind[2]);
            engine.execute("SHOW " + kind[0] + " LIKE '" + name + "'");
            assertAnswer(created, listing);
        }
        engine.execute("DROP DATABASE tw_db");
    }

    /** Each statement is refused as given, and what the query reads stays. */
    private void assertRefusals(final String[][] refused, final String query, final String stays) {
        for (final String[] cell : refused) {
            assertAnswer(cell[1], cell[0]);
            assertAnswer(stays, query);
        }
    }

    /** Each statement is refused as given, and the listing keeps showing the old object. */
    private void assertShown(final String shown, final String columns, final String stays, final String[][] refused) {
        for (final String[] cell : refused) {
            assertAnswer(cell[1], cell[0]);
            engine.execute("SHOW " + shown);
            assertAnswer(stays, "SELECT " + columns + " FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
        }
    }
}
