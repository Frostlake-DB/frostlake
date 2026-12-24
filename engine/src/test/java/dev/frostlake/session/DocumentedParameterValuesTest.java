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

package dev.frostlake.session;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every value the parameters reference documents for a parameter of a fixed vocabulary is taken written bare, at
 * the level the parameter belongs to and among the properties of a CREATE that lists it: a session's by ALTER SESSION
 * and by a new user, the account's own by ALTER ACCOUNT, a database's by ALTER DATABASE and by a new schema, a task's
 * by a new task and by ALTER TASK, a routine's by ALTER PROCEDURE and ALTER FUNCTION. Two of the documented values
 * are reserved words - ALL, of METRIC_LEVEL, AUTO_EVENT_LOGGING and the two SPCS workload lists, and ON, of
 * SQL_TRACE_QUERY_TEXT - and are read as the others are, each after its parameter's name alone.
 *
 * <p>The statements here change the account and users, so the class runs on an engine of its own and is never sent
 * to an account.
 */
public class DocumentedParameterValuesTest {

    private static final String DONE = "Statement executed successfully.";

    private static final String READ = " ->> SELECT \"key\", \"value\", \"level\" FROM $1";

    private static final String METRIC_ROW_TAIL =
        "METRIC_LEVEL value to control whether to emit metrics to Event Table|STRING";

    private static final String SYNTAX = "REFUSED SQL compilation error: | syntax error line 1 at position ";

    /**
     * A session parameter and the values documented for it, each as written and, after an {@code =}, as the
     * parameter then holds it where that differs.
     */
    private static final String[][] SESSION = {
        {"ACTIVE_PYTHON_PROFILER", "LINE", "MEMORY"},
        {"BINARY_INPUT_FORMAT", "HEX", "BASE64", "UTF8"},
        {"BINARY_OUTPUT_FORMAT", "HEX", "BASE64"},
        {"CLIENT_TIMESTAMP_TYPE_MAPPING", "TIMESTAMP_LTZ", "TIMESTAMP_NTZ"},
        {"DATE_INPUT_FORMAT", "AUTO"},
        {"DEFAULT_NULL_ORDERING", "FIRST", "LAST"},
        {"ENABLE_UNLOAD_PHYSICAL_TYPE_OPTIMIZATION", "TRUE=true", "FALSE=false"},
        {"GEOGRAPHY_OUTPUT_FORMAT", "GeoJSON=GEOJSON", "WKT", "WKB", "EWKT", "EWKB"},
        {"GEOMETRY_OUTPUT_FORMAT", "GeoJSON=GEOJSON", "WKT", "WKB", "EWKT", "EWKB"},
        {"LOG_EVENT_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"LOG_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"METRIC_LEVEL", "ALL", "NONE"},
        {"TIME_INPUT_FORMAT", "AUTO"},
        {"TIMESTAMP_INPUT_FORMAT", "AUTO"},
        {"TIMESTAMP_TYPE_MAPPING", "TIMESTAMP_LTZ", "TIMESTAMP_NTZ", "TIMESTAMP_TZ"},
        {"TIMEZONE", "UTC"},
        {"TRACE_LEVEL", "ALWAYS", "ON_EVENT", "OFF"},
        {"UNSUPPORTED_DDL_ACTION", "IGNORE", "FAIL"},
    };

    /** The parameters of the account alone. */
    private static final String[][] ACCOUNT = {
        {"ALLOWED_SPCS_WORKLOAD_TYPES", "USER", "NOTEBOOK", "STREAMLIT", "MODEL_SERVING", "ML_JOB", "ALL"},
        {"CORTEX_ENABLED_CROSS_REGION", "DISABLED", "ANY_REGION", "AWS_JP", "AWS_APJ", "AWS_AU", "AWS_EU", "AWS_US",
            "AWS_GLOBAL", "AZURE_EU", "AZURE_US", "AZURE_GLOBAL", "GCP_US", "GCP_GLOBAL"},
        {"DISALLOWED_SPCS_WORKLOAD_TYPES", "USER", "NOTEBOOK", "STREAMLIT", "MODEL_SERVING", "ML_JOB", "ALL"},
        {"READ_CONSISTENCY_MODE", "SESSION", "GLOBAL"},
        {"SQL_TRACE_QUERY_TEXT", "ON", "OFF"},
        {"USE_WORKSPACES_FOR_SQL", "always=ALWAYS", "never=NEVER"},
    };

    /** The parameters of a database and a schema. */
    private static final String[][] CONTAINER = {
        {"CATALOG", "SNOWFLAKE"},
        {"DEFAULT_METADATA_WRITE_FORMAT", "SNOWFLAKE", "ICEBERG"},
        {"LOG_EVENT_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"LOG_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"METRIC_LEVEL", "ALL", "NONE"},
        {"STORAGE_SERIALIZATION_POLICY", "COMPATIBLE", "OPTIMIZED"},
        {"TRACE_LEVEL", "ALWAYS", "ON_EVENT", "OFF"},
    };

    /** The parameters of a task. */
    private static final String[][] TASK = {
        {"LOG_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"SERVERLESS_TASK_MAX_STATEMENT_SIZE", "XSMALL", "SMALL", "MEDIUM", "LARGE", "XLARGE", "X2LARGE", "XXLARGE"},
        {"SERVERLESS_TASK_MIN_STATEMENT_SIZE", "XSMALL", "SMALL", "MEDIUM", "LARGE", "XLARGE", "X2LARGE", "XXLARGE"},
        {"SUSPEND_TASK_AFTER_NUM_FAILURES", "0", "10"},
        {"USER_TASK_MANAGED_INITIAL_WAREHOUSE_SIZE", "XSMALL", "SMALL", "MEDIUM", "LARGE", "XLARGE", "X2LARGE",
            "XXLARGE"},
    };

    /** The parameters of a procedure, which are a function's too but for the first. */
    private static final String[][] ROUTINE = {
        {"AUTO_EVENT_LOGGING", "LOGGING", "TRACING", "ALL", "OFF"},
        {"LOG_EVENT_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"LOG_LEVEL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "OFF"},
        {"METRIC_LEVEL", "ALL", "NONE"},
        {"TRACE_LEVEL", "ALWAYS", "ON_EVENT", "OFF"},
    };

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE dv_db");
        engine.execute("USE SCHEMA dv_db.public");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** A statement's answer: its rows, cells joined by a bar and rows by {@code " ;; "}, or its refusal on one line. */
    private String answer(final String sql) {
        try {
            final ResultSet rs = engine.executeQuery(sql);
            final StringBuilder out = new StringBuilder();
            boolean firstRow = true;
            while (rs.next()) {
                if (!firstRow) {
                    out.append(" ;; ");
                }
                firstRow = false;
                for (int c = 0; c < rs.getColumnCount(); c++) {
                    out.append(c == 0 ? "" : "|").append(String.valueOf(rs.getValue(c)).replace("\n", " | "));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + String.valueOf(refused.getMessage()).replace("\n", " | ");
        }
    }

    private void assertCells(final String[][] cells) {
        for (final String[] cell : cells) {
            assertEquals(cell[1], answer(cell[0]), cell[0]);
        }
    }

    /** The value as the statement writes it. */
    private static String written(final String value) {
        final int held = value.indexOf('=');
        return held < 0 ? value : value.substring(0, held);
    }

    /** The value as the parameter holds it once set. */
    private static String held(final String value) {
        return value.substring(value.indexOf('=') + 1);
    }

    /** Runs a statement that sets a parameter and asserts the level's listing then holds the value at that level. */
    private void assertSets(final String set, final String answered, final String parameter, final String value,
                            final String scope, final String level) {
        assertEquals(answered, answer(set), set);
        assertEquals(parameter + "|" + held(value) + "|" + level,
            answer("SHOW PARAMETERS LIKE '" + parameter + "' IN " + scope + READ), set);
    }

    @Test
    public void aSessionParametersValuesBare() {
        for (final String[] parameter : SESSION) {
            for (int i = 1; i < parameter.length; i++) {
                final String assignment = parameter[0] + " = " + written(parameter[i]);
                assertSets("ALTER SESSION SET " + assignment, DONE, parameter[0], parameter[i], "SESSION", "SESSION");
                assertSets("CREATE OR REPLACE USER dv_user " + assignment, "User DV_USER successfully created.",
                    parameter[0], parameter[i], "USER dv_user", "USER");
            }
            assertEquals(DONE, answer("ALTER SESSION UNSET " + parameter[0]));
        }
    }

    @Test
    public void anAccountParametersValuesBare() {
        for (final String[] parameter : ACCOUNT) {
            for (int i = 1; i < parameter.length; i++) {
                assertSets("ALTER ACCOUNT SET " + parameter[0] + " = " + written(parameter[i]), DONE, parameter[0],
                    parameter[i], "ACCOUNT", "ACCOUNT");
            }
        }
    }

    @Test
    public void aContainerParametersValuesBare() {
        for (final String[] parameter : CONTAINER) {
            for (int i = 1; i < parameter.length; i++) {
                final String assignment = parameter[0] + " = " + written(parameter[i]);
                assertSets("ALTER DATABASE dv_db SET " + assignment, DONE, parameter[0], parameter[i],
                    "DATABASE dv_db", "DATABASE");
                assertSets("CREATE OR REPLACE SCHEMA dv_db.dv_schema " + assignment,
                    "Schema DV_SCHEMA successfully created.", parameter[0], parameter[i], "SCHEMA dv_db.dv_schema",
                    "SCHEMA");
                assertSets("CREATE OR REPLACE DATABASE dv_db2 " + assignment, "Database DV_DB2 successfully created.",
                    parameter[0], parameter[i], "DATABASE dv_db2", "DATABASE");
            }
        }
    }

    @Test
    public void aTaskParametersValuesBare() {
        for (final String[] parameter : TASK) {
            for (int i = 1; i < parameter.length; i++) {
                final String assignment = parameter[0] + " = " + written(parameter[i]);
                assertSets("CREATE OR REPLACE TASK dv_task SCHEDULE = '5 MINUTE' " + assignment + " AS SELECT 1",
                    "Task DV_TASK successfully created.", parameter[0], parameter[i], "TASK dv_task", "TASK");
                engine.execute("CREATE OR REPLACE TASK dv_task2 SCHEDULE = '5 MINUTE' AS SELECT 1");
                assertSets("ALTER TASK dv_task2 SET " + assignment, DONE, parameter[0], parameter[i], "TASK dv_task2",
                    "TASK");
            }
        }
    }

    @Test
    public void aRoutineParametersValuesBare() {
        engine.execute("CREATE PROCEDURE dv_proc() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'");
        engine.execute("CREATE FUNCTION dv_func() RETURNS INT AS '1'");
        for (final String[] parameter : ROUTINE) {
            for (int i = 1; i < parameter.length; i++) {
                final String assignment = parameter[0] + " = " + written(parameter[i]);
                assertSets("ALTER PROCEDURE dv_proc() SET " + assignment, DONE, parameter[0], parameter[i],
                    "PROCEDURE dv_proc()", "PROCEDURE");
                if ("AUTO_EVENT_LOGGING".equals(parameter[0])) {
                    // The procedure's own parameter: a function reads the value and refuses the parameter.
                    assertEquals("REFUSED SQL compilation error: | cannot set parameter 'AUTO_EVENT_LOGGING' at "
                        + "'FUNCTION'", answer("ALTER FUNCTION dv_func() SET " + assignment));
                } else {
                    assertSets("ALTER FUNCTION dv_func() SET " + assignment, DONE, parameter[0], parameter[i],
                        "FUNCTION dv_func()", "FUNCTION");
                }
            }
        }
    }

    /** The account's SET takes the reserved words, in any letter case, among other assignments, each row whole. */
    @Test
    public void theAccountTakesTheReservedWords() {
        assertCells(new String[][] {
            {"ALTER ACCOUNT SET METRIC_LEVEL = ALL", DONE},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN ACCOUNT", "METRIC_LEVEL|ALL|NONE|ACCOUNT|" + METRIC_ROW_TAIL},
            // A session without a value of its own runs with the account's.
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SESSION", "METRIC_LEVEL|ALL|NONE|ACCOUNT|" + METRIC_ROW_TAIL},
            {"ALTER ACCOUNT SET METRIC_LEVEL = NONE", DONE},
            {"ALTER ACCOUNT SET metric_level = all", DONE},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN ACCOUNT", "METRIC_LEVEL|ALL|NONE|ACCOUNT|" + METRIC_ROW_TAIL},
            {"ALTER ACCOUNT SET SQL_TRACE_QUERY_TEXT = ON", DONE},
            {"SHOW PARAMETERS LIKE 'SQL_TRACE_QUERY_TEXT' IN ACCOUNT",
                "SQL_TRACE_QUERY_TEXT|ON|OFF|ACCOUNT|If set to be 'on', we allow collecting query text in sql "
                    + "tracing|STRING"},
            {"ALTER ACCOUNT SET SQL_TRACE_QUERY_TEXT = OFF", DONE},
            {"ALTER ACCOUNT SET sql_trace_query_text = on", DONE},
            {"SHOW PARAMETERS LIKE 'SQL_TRACE_QUERY_TEXT' IN ACCOUNT" + READ, "SQL_TRACE_QUERY_TEXT|ON|ACCOUNT"},
            {"ALTER ACCOUNT SET ALLOWED_SPCS_WORKLOAD_TYPES = NOTEBOOK, DISALLOWED_SPCS_WORKLOAD_TYPES = ALL", DONE},
            {"SHOW PARAMETERS LIKE '%SPCS_WORKLOAD_TYPES' IN ACCOUNT" + READ,
                "ALLOWED_SPCS_WORKLOAD_TYPES|NOTEBOOK|ACCOUNT ;; DISALLOWED_SPCS_WORKLOAD_TYPES|ALL|ACCOUNT"},
            {"ALTER ACCOUNT SET LOG_LEVEL = INFO METRIC_LEVEL = ALL SQL_TRACE_QUERY_TEXT = ON", DONE},
            {"SHOW PARAMETERS LIKE '%_LEVEL' IN ACCOUNT" + READ + " WHERE \"level\" <> ''",
                "LOG_LEVEL|INFO|ACCOUNT ;; METRIC_LEVEL|ALL|ACCOUNT"},
            {"ALTER ACCOUNT UNSET METRIC_LEVEL, SQL_TRACE_QUERY_TEXT, LOG_LEVEL", DONE},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN ACCOUNT", "METRIC_LEVEL|NONE|NONE||" + METRIC_ROW_TAIL},
        });
    }

    /** A user takes the word among a new user's properties and in an ALTER USER, named or the session's own. */
    @Test
    public void aUserTakesTheReservedWord() {
        assertCells(new String[][] {
            {"CREATE USER dv_user METRIC_LEVEL = ALL", "User DV_USER successfully created."},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN USER dv_user", "METRIC_LEVEL|ALL|NONE|USER|" + METRIC_ROW_TAIL},
            {"CREATE OR REPLACE USER dv_user LOG_LEVEL = INFO METRIC_LEVEL = ALL COMMENT = 'c'",
                "User DV_USER successfully created."},
            {"SHOW PARAMETERS LIKE '%_LEVEL' IN USER dv_user" + READ + " WHERE \"level\" <> ''",
                "LOG_LEVEL|INFO|USER ;; METRIC_LEVEL|ALL|USER"},
            {"ALTER USER dv_user SET METRIC_LEVEL = NONE", DONE},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN USER dv_user", "METRIC_LEVEL|NONE|NONE|USER|" + METRIC_ROW_TAIL},
            {"ALTER USER dv_user SET COMMENT = 'd', METRIC_LEVEL = all", DONE},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN USER dv_user", "METRIC_LEVEL|ALL|NONE|USER|" + METRIC_ROW_TAIL},
            {"ALTER USER SET METRIC_LEVEL = ALL", DONE},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN USER", "METRIC_LEVEL|ALL|NONE|USER|" + METRIC_ROW_TAIL},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SESSION", "METRIC_LEVEL|ALL|NONE|USER|" + METRIC_ROW_TAIL},
            {"ALTER USER UNSET METRIC_LEVEL", DONE},
        });
    }

    /**
     * After a name that documents no such word, the word is the syntax error any value no rule reads is. The
     * account's SET and a named user's tell every fault of their list at its first name, and the session's own user's
     * at the SET; a new user's list tells the word.
     */
    @Test
    public void theWordIsNoValueOfAnotherNameOnTheAccountOrAUser() {
        engine.execute("CREATE USER dv_user");
        assertCells(new String[][] {
            {"ALTER ACCOUNT SET LOG_LEVEL = ALL", SYNTAX + "18 unexpected 'LOG_LEVEL'."},
            {"ALTER ACCOUNT SET QUERY_TAG = ALL", SYNTAX + "18 unexpected 'QUERY_TAG'."},
            {"ALTER ACCOUNT SET AUTOCOMMIT = ON", SYNTAX + "18 unexpected 'AUTOCOMMIT'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL = ON", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET NOSUCH = ALL", SYNTAX + "18 unexpected 'NOSUCH'."},
            {"ALTER ACCOUNT SET \"METRIC_LEVEL\" = ALL", SYNTAX + "18 unexpected '\"METRIC_LEVEL\"'."},
            // A reserved word no parameter documents, a value left out, and what follows the word.
            {"ALTER ACCOUNT SET METRIC_LEVEL = SELECT", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL =", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL = ALL x", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL = ALL,", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL = ALL.x", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL = ALL (SELECT 1)", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER ACCOUNT SET METRIC_LEVEL = (ALL)", SYNTAX + "18 unexpected 'METRIC_LEVEL'."},
            {"ALTER USER dv_user SET LOG_LEVEL = ALL", SYNTAX + "23 unexpected 'LOG_LEVEL'."},
            {"ALTER USER dv_user SET METRIC_LEVEL = ON", SYNTAX + "23 unexpected 'METRIC_LEVEL'."},
            {"ALTER USER dv_user SET METRIC_LEVEL = SELECT", SYNTAX + "23 unexpected 'METRIC_LEVEL'."},
            {"ALTER USER dv_user SET COMMENT = ALL", SYNTAX + "23 unexpected 'COMMENT'."},
            {"ALTER USER dv_user SET DISABLED = ON", SYNTAX + "23 unexpected 'DISABLED'."},
            {"ALTER USER dv_user SET METRIC_LEVEL = ALL x", SYNTAX + "23 unexpected 'METRIC_LEVEL'."},
            {"ALTER USER SET LOG_LEVEL = ALL", SYNTAX + "11 unexpected 'SET'."},
            {"CREATE USER dv_user2 LOG_LEVEL = ALL", SYNTAX + "33 unexpected 'ALL'."},
            {"CREATE USER dv_user2 METRIC_LEVEL = ON", SYNTAX + "36 unexpected 'ON'."},
            {"CREATE USER dv_user2 COMMENT = ALL", SYNTAX + "31 unexpected 'ALL'."},
            {"CREATE USER dv_user2 METRIC_LEVEL = SELECT", SYNTAX + "36 unexpected 'SELECT'."},
        });
    }
}
