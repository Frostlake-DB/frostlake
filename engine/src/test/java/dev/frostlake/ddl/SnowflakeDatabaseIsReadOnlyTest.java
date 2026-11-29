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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The SNOWFLAKE database is the share an account ships with: it cannot be cloned, renamed, altered, commented on,
 * dropped or replaced, its schemas are its own, no object is created in it and none of its tables or views is
 * changed. It holds no PUBLIC schema, and a session that names no database stands in none. The CREATE refusals,
 * the write of a view's rows and the empty namespace are live-verified.
 */
public class SnowflakeDatabaseIsReadOnlyTest {

    private static final String READ_ONLY = "Database 'SNOWFLAKE' is read-only";
    private static final String CREATE_SCHEMA =
        "SQL execution error: Creating schema on shared database 'SNOWFLAKE' is not allowed.";

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE p");
        // A role below ACCOUNTADMIN sees only part of the SNOWFLAKE database; every schema of it is named here.
        engine.execute("USE ROLE ACCOUNTADMIN");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private String refusal(final String sql) {
        try {
            engine.execute(sql);
            return "not refused";
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage());
        }
    }

    private String scalar(final String sql) {
        final List<Row> rows = engine.executeQuery(sql).getRows();
        return rows.isEmpty() ? "no row" : String.valueOf(rows.get(0).getValue(0));
    }

    @Test
    public void theDatabaseItselfIsNotChanged() {
        assertEquals(READ_ONLY, refusal("CREATE DATABASE snow_copy CLONE SNOWFLAKE"));
        assertEquals(READ_ONLY, refusal("ALTER DATABASE SNOWFLAKE RENAME TO snow2"));
        assertEquals(READ_ONLY, refusal("ALTER DATABASE SNOWFLAKE SET COMMENT = 'x'"));
        assertEquals(READ_ONLY, refusal("ALTER DATABASE SNOWFLAKE SET DATA_RETENTION_TIME_IN_DAYS = 5"));
        assertEquals(READ_ONLY, refusal("COMMENT ON DATABASE SNOWFLAKE IS 'y'"));
        assertEquals(READ_ONLY, refusal("DROP DATABASE SNOWFLAKE"));
        assertEquals(READ_ONLY, refusal("DROP DATABASE IF EXISTS SNOWFLAKE"));
        assertEquals(READ_ONLY, refusal("CREATE OR REPLACE DATABASE SNOWFLAKE"));
        // INFORMATION_SCHEMA.DATABASES leaves the SNOWFLAKE database out; SHOW DATABASES lists it.
        assertEquals("1", scalar("SHOW DATABASES LIKE 'SNOWFLAKE' ->> SELECT COUNT(*) FROM $1 WHERE \"comment\" = ''"));
        assertEquals("0", scalar("SELECT COUNT(*) FROM p.INFORMATION_SCHEMA.DATABASES"
            + " WHERE DATABASE_NAME IN ('SNOW_COPY', 'SNOW2')"));
        // Over the database it already is, IF NOT EXISTS changes nothing and says so.
        engine.execute("CREATE DATABASE IF NOT EXISTS SNOWFLAKE");
    }

    @Test
    public void itsSchemasAreItsOwn() {
        assertEquals(CREATE_SCHEMA, refusal("CREATE SCHEMA SNOWFLAKE.mine"));
        assertEquals(CREATE_SCHEMA, refusal("CREATE OR REPLACE SCHEMA SNOWFLAKE.CORE"));
        assertEquals(CREATE_SCHEMA, refusal("CREATE SCHEMA SNOWFLAKE.c2 CLONE p.PUBLIC"));
        // Over a schema it holds, IF NOT EXISTS is refused as well.
        assertEquals(CREATE_SCHEMA, refusal("CREATE SCHEMA IF NOT EXISTS SNOWFLAKE.CORE"));
        assertEquals(READ_ONLY, refusal("ALTER SCHEMA SNOWFLAKE.CORE RENAME TO SNOWFLAKE.core2"));
        assertEquals(READ_ONLY, refusal("ALTER SCHEMA SNOWFLAKE.CORE SET COMMENT = 'c'"));
        assertEquals(READ_ONLY, refusal("COMMENT ON SCHEMA SNOWFLAKE.CORE IS 'c'"));
        assertEquals(READ_ONLY, refusal("DROP SCHEMA SNOWFLAKE.CORE"));
        engine.execute("CREATE SCHEMA p.s");
        assertEquals(READ_ONLY, refusal("ALTER SCHEMA p.s RENAME TO SNOWFLAKE.s"));
        // None was added, and it holds no PUBLIC schema: the schemas are the share's own.
        assertEquals("ACCOUNT_USAGE,ALERT,BCR_ROLLOUT,BILLING,CORE,CORTEX,DATA_PRIVACY,DATA_SHARING_USAGE,IMAGES,"
            + "MARKETPLACE_NOTIFICATION,ML,MONITORING,NOTIFICATION,ORGANIZATION_USAGE,READER_ACCOUNT_USAGE,"
            + "SNOWPARK,SNOWPARK_CONNECT,WORKLOAD_INSIGHTS,WORKLOAD_OPTIMIZATION",
            scalar("SELECT LISTAGG(SCHEMA_NAME, ',') WITHIN GROUP (ORDER BY SCHEMA_NAME)"
                + " FROM SNOWFLAKE.INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME <> 'INFORMATION_SCHEMA'"));
        engine.execute("DROP SCHEMA IF EXISTS SNOWFLAKE.nope");
    }

    @Test
    public void noObjectIsCreatedInIt() {
        final String[][] kinds = {
            {"table", "CREATE TABLE SNOWFLAKE.CORE.mine (a INT)"},
            {"table", "CREATE OR REPLACE TABLE SNOWFLAKE.CORE.mine (a INT)"},
            {"table", "CREATE TABLE IF NOT EXISTS SNOWFLAKE.CORE.mine (a INT)"},
            {"table", "CREATE TEMPORARY TABLE SNOWFLAKE.CORE.mine (a INT)"},
            {"table", "CREATE TABLE SNOWFLAKE.CORE.mine AS SELECT 1 a"},
            {"view", "CREATE VIEW SNOWFLAKE.CORE.mine AS SELECT 1 a"},
            {"sequence", "CREATE SEQUENCE SNOWFLAKE.CORE.mine"},
            {"stage", "CREATE STAGE SNOWFLAKE.CORE.mine"},
            {"function", "CREATE FUNCTION SNOWFLAKE.CORE.mine() RETURNS INT AS '1'"},
            {"procedure", "CREATE PROCEDURE SNOWFLAKE.CORE.mine() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'"},
            {"file_format", "CREATE FILE FORMAT SNOWFLAKE.CORE.mine TYPE = CSV"},
            {"task", "CREATE TASK SNOWFLAKE.CORE.mine SCHEDULE = '60 MINUTE' AS SELECT 1"},
            {"tag", "CREATE TAG SNOWFLAKE.CORE.mine"},
            {"masking_policy", "CREATE MASKING POLICY SNOWFLAKE.CORE.mine AS (v STRING) RETURNS STRING -> v"},
            {"alert", "CREATE ALERT SNOWFLAKE.CORE.mine SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1"},
            {"database_role", "CREATE DATABASE ROLE SNOWFLAKE.mine"},
        };
        for (final String[] kind : kinds) {
            assertEquals("SQL execution error: Creating " + kind[0] + " on shared database 'SNOWFLAKE' is not allowed.",
                refusal(kind[1]), kind[1]);
        }
        // Standing in one of its schemas, an unqualified name is refused alike; with no current schema the
        // statement is refused for that, and in a schema it does not hold, for the schema.
        engine.execute("USE DATABASE SNOWFLAKE");
        assertEquals("Cannot perform CREATE TABLE. This session does not have a current schema. Call 'USE SCHEMA',"
            + " or use a qualified name.", refusal("CREATE TABLE mine (a INT)"));
        engine.execute("USE SCHEMA SNOWFLAKE.CORE");
        assertEquals("SQL execution error: Creating table on shared database 'SNOWFLAKE' is not allowed.",
            refusal("CREATE TABLE mine (a INT)"));
        assertEquals(true, refusal("CREATE TABLE SNOWFLAKE.PUBLIC.mine (a INT)")
            .contains("Schema 'SNOWFLAKE.PUBLIC' does not exist or not authorized."));
        assertEquals("0", scalar("SHOW TABLES IN SCHEMA SNOWFLAKE.CORE ->> SELECT COUNT(*) FROM $1"));
    }

    @Test
    public void itsTablesAndViewsAreNotChanged() {
        final String refused = "SQL access control error:\nInsufficient privileges to operate on view 'QUERY_HISTORY'."
            + " Provider share does not have sufficient privileges.";
        assertEquals(refused, refusal("DELETE FROM SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY WHERE FALSE"));
        assertEquals(refused, refusal("INSERT INTO SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY"
            + " SELECT * FROM SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY WHERE FALSE"));
        assertEquals(refused, refusal("UPDATE SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY SET QUERY_TEXT = 'x' WHERE FALSE"));
        assertEquals(refused, refusal("DROP VIEW SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY"));
        assertEquals(refused, refusal("COMMENT ON VIEW SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY IS 'x'"));
        engine.execute("CREATE TABLE p.PUBLIC.t (a INT)");
        assertEquals(READ_ONLY, refusal("ALTER TABLE p.PUBLIC.t RENAME TO SNOWFLAKE.CORE.t"));
        assertEquals("true", scalar("SELECT COUNT(*) >= 0 FROM SNOWFLAKE.ACCOUNT_USAGE.QUERY_HISTORY"));
    }

    @Test
    public void aNewSessionStandsInNoDatabase() {
        final DatabaseEngine fresh = new DatabaseEngine();
        try {
            final Row namespace = fresh.executeQuery("SELECT CURRENT_DATABASE(), CURRENT_SCHEMA()").getRows().get(0);
            assertEquals(null, namespace.getValue(0));
            assertEquals(null, namespace.getValue(1));
            try {
                fresh.execute("CREATE TABLE t (x INT)");
                assertEquals("refused", "not refused");
            } catch (final RuntimeException refused) {
                assertEquals("Cannot perform CREATE TABLE. This session does not have a current database. Call"
                    + " 'USE DATABASE', or use a qualified name.", refused.getMessage());
            }
            // Creating a database makes it the current one, with its PUBLIC schema.
            fresh.execute("CREATE DATABASE mine");
            fresh.execute("CREATE TABLE t (x INT)");
            assertEquals("MINE", fresh.executeQuery("SELECT CURRENT_DATABASE()").getRows().get(0).getValue(0));
        } finally {
            fresh.shutdown();
        }
    }
}
