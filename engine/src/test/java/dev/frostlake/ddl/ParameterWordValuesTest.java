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

/**
 * A parameter's value written as the reserved word it documents: METRIC_LEVEL's ALL is taken unquoted wherever the
 * parameter is set - on the session, a database, a schema, a task, an alert, a function and a procedure, in an ALTER
 * and among the properties of a CREATE - as its quoted spelling and its other value, NONE, are. An object that holds
 * no such parameter reads the value and refuses the parameter for its level, in the words it has for any other value
 * of it. A routine's levels take a word as a session's do.
 *
 * <p>The word is a value only after the name of a parameter that documents it: after another name, and written as
 * part of a name, before a parenthesis or inside a list, it stays the syntax error it is wherever a value is read,
 * as every reserved word no parameter documents does.
 */
public class ParameterWordValuesTest extends MeasuredCellsTestSupport {

    private static final String DONE = "Statement executed successfully.";

    private static final String METRIC_ROW_TAIL =
        "METRIC_LEVEL value to control whether to emit metrics to Event Table|STRING";

    private static final String SYNTAX = "REFUSED SQL compilation error: | syntax error line 1 at position ";

    @Test
    public void theSessionTakesTheWord() {
        try {
            assertCells(new String[][] {
                {"ALTER SESSION SET METRIC_LEVEL = ALL", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL'", "METRIC_LEVEL|ALL|NONE|SESSION|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                {"ALTER SESSION SET METRIC_LEVEL = NONE", DONE, ENGINE_ONLY},
                {"ALTER SESSION SET metric_level = all", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL'", "METRIC_LEVEL|ALL|NONE|SESSION|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                {"ALTER SESSION SET METRIC_LEVEL = NONE, LOG_LEVEL = INFO", DONE, ENGINE_ONLY},
                {"ALTER SESSION SET LOG_LEVEL = WARN METRIC_LEVEL = ALL TRACE_LEVEL = ALWAYS", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE '%_LEVEL' IN SESSION ->> SELECT \"key\", \"value\", \"level\" FROM $1 "
                        + "WHERE \"level\" <> ''",
                    "LOG_LEVEL|WARN|SESSION ;; METRIC_LEVEL|ALL|SESSION ;; TRACE_LEVEL|ALWAYS|SESSION", ENGINE_ONLY},
                {"ALTER SESSION UNSET METRIC_LEVEL, LOG_LEVEL, TRACE_LEVEL", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL'", "METRIC_LEVEL|NONE|NONE||" + METRIC_ROW_TAIL, ENGINE_ONLY},
            });
        } finally {
            engine.execute("ALTER SESSION UNSET METRIC_LEVEL, LOG_LEVEL, TRACE_LEVEL");
        }
    }

    @Test
    public void aDatabaseAndASchemaTakeTheWord() {
        try {
            assertCells(new String[][] {
                {"CREATE DATABASE pw_db METRIC_LEVEL = ALL", "Database PW_DB successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN DATABASE pw_db",
                    "METRIC_LEVEL|ALL|NONE|DATABASE|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"CREATE OR REPLACE DATABASE pw_db LOG_LEVEL = WARN metric_level = all COMMENT = 'c'",
                    "Database PW_DB successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE '%_LEVEL' IN DATABASE pw_db ->> SELECT \"key\", \"value\", \"level\" FROM $1",
                    "LOG_EVENT_LEVEL|OFF| ;; LOG_LEVEL|WARN|DATABASE ;; METRIC_LEVEL|ALL|DATABASE ;; TRACE_LEVEL|OFF|",
                    ENGINE_ONLY},
                {"CREATE SCHEMA pw_db.s1 METRIC_LEVEL = ALL", "Schema S1 successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SCHEMA pw_db.s1",
                    "METRIC_LEVEL|ALL|NONE|SCHEMA|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"CREATE OR REPLACE SCHEMA pw_db.s1 WITH MANAGED ACCESS METRIC_LEVEL = ALL, COMMENT = 'c'",
                    "Schema S1 successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SCHEMA pw_db.s1",
                    "METRIC_LEVEL|ALL|NONE|SCHEMA|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"CREATE OR ALTER SCHEMA pw_db.s2 METRIC_LEVEL = ALL", "Schema S2 successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SCHEMA pw_db.s2",
                    "METRIC_LEVEL|ALL|NONE|SCHEMA|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"ALTER SCHEMA pw_db.s2 SET METRIC_LEVEL = NONE", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SCHEMA pw_db.s2",
                    "METRIC_LEVEL|NONE|NONE|SCHEMA|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"ALTER SCHEMA pw_db.s2 SET METRIC_LEVEL = ALL", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN SCHEMA pw_db.s2",
                    "METRIC_LEVEL|ALL|NONE|SCHEMA|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"CREATE OR REPLACE TRANSIENT DATABASE pw_db2 METRIC_LEVEL = NONE",
                    "Database PW_DB2 successfully created.", ENGINE_ONLY},
                {"ALTER DATABASE pw_db2 SET METRIC_LEVEL = ALL", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN DATABASE pw_db2",
                    "METRIC_LEVEL|ALL|NONE|DATABASE|" + METRIC_ROW_TAIL, ENGINE_ONLY},
                {"ALTER DATABASE pw_db2 SET LOG_LEVEL = ERROR, METRIC_LEVEL = ALL", DONE, ENGINE_ONLY},
                {"ALTER DATABASE pw_db2 UNSET METRIC_LEVEL", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN DATABASE pw_db2", "METRIC_LEVEL|NONE|NONE||" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
            });
        } finally {
            engine.execute("DROP DATABASE IF EXISTS pw_db");
            engine.execute("DROP DATABASE IF EXISTS pw_db2");
        }
    }

    @Test
    public void aRoutineTakesTheWordAndItsLevelsAsWords() {
        engine.execute("CREATE OR REPLACE FUNCTION pw_f(a INT) RETURNS INT AS 'a'");
        engine.execute("CREATE OR REPLACE PROCEDURE pw_p() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'");
        assertCells(new String[][] {
            {"ALTER FUNCTION pw_f(INT) SET METRIC_LEVEL = ALL", DONE, ENGINE_ONLY},
            {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN FUNCTION pw_f(INT)",
                "METRIC_LEVEL|ALL|NONE|FUNCTION|" + METRIC_ROW_TAIL, ENGINE_ONLY},
            // The documentation's own statement for a function's level.
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = WARN", DONE},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = warn TRACE_LEVEL = on_event, METRIC_LEVEL = none", DONE,
                ENGINE_ONLY},
            {"SHOW PARAMETERS LIKE '%_LEVEL' IN FUNCTION pw_f(INT) ->> SELECT \"key\", \"value\", \"level\" FROM $1",
                "LOG_EVENT_LEVEL|OFF| ;; LOG_LEVEL|WARN|FUNCTION ;; METRIC_LEVEL|NONE|FUNCTION ;; "
                    + "TRACE_LEVEL|ON_EVENT|FUNCTION", ENGINE_ONLY},
            {"ALTER PROCEDURE pw_p() SET METRIC_LEVEL = ALL AUTO_EVENT_LOGGING = ALL", DONE, ENGINE_ONLY},
            {"SHOW PARAMETERS IN PROCEDURE pw_p() ->> SELECT \"key\", \"value\", \"level\" FROM $1 "
                    + "WHERE \"level\" <> ''",
                "AUTO_EVENT_LOGGING|ALL|PROCEDURE ;; METRIC_LEVEL|ALL|PROCEDURE", ENGINE_ONLY},
            {"ALTER PROCEDURE pw_p() SET AUTO_EVENT_LOGGING = TRACING, LOG_LEVEL = \"debug\"", DONE, ENGINE_ONLY},
            {"SHOW PARAMETERS IN PROCEDURE pw_p() ->> SELECT \"key\", \"value\", \"level\" FROM $1 "
                    + "WHERE \"level\" <> ''",
                "AUTO_EVENT_LOGGING|TRACING|PROCEDURE ;; LOG_LEVEL|debug|PROCEDURE ;; METRIC_LEVEL|ALL|PROCEDURE",
                ENGINE_ONLY},
            // A word is judged as a string of the same letters is.
            {"ALTER FUNCTION pw_f(INT) SET AUTO_EVENT_LOGGING = ALL",
                "REFUSED SQL compilation error: | cannot set parameter 'AUTO_EVENT_LOGGING' at 'FUNCTION'",
                ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = bogus",
                "REFUSED Invalid value for log level. Allowed values are TRACE,DEBUG,INFO,WARN,ERROR,FATAL,OFF.",
                ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET METRIC_LEVEL = OFF",
                "REFUSED Invalid value for metric level. Allowed values are ALL,NONE.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET ENABLE_CONSOLE_OUTPUT = yes",
                "REFUSED SQL compilation error: | invalid value [yes] for parameter 'ENABLE_CONSOLE_OUTPUT'",
                ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET ENABLE_CONSOLE_OUTPUT = true", DONE},
            // Only a routine's parameters take a word; any other name's is refused where it stands.
            {"ALTER FUNCTION pw_f(INT) SET COMMENT = abc", SYNTAX + "39 unexpected 'abc'.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET NOSUCH = abc", SYNTAX + "38 unexpected 'abc'.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = ALL", SYNTAX + "41 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = SELECT", SYNTAX + "41 unexpected 'SELECT'.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = a.b", SYNTAX + "42 unexpected '.'.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = WARN x", SYNTAX + "47 unexpected '<EOF>'.", ENGINE_ONLY},
            {"ALTER FUNCTION pw_f(INT) SET LOG_LEVEL = ON x", SYNTAX + "41 unexpected 'ON'.", ENGINE_ONLY},
        });
    }

    @Test
    public void aTaskAndAnAlertTakeTheWord() {
        try {
            assertCells(new String[][] {
                {"CREATE OR REPLACE TASK pw_t SCHEDULE = '5 MINUTE' METRIC_LEVEL = ALL AS SELECT 1",
                    "Task PW_T successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN TASK pw_t", "METRIC_LEVEL|ALL|NONE|TASK|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                {"ALTER TASK pw_t SET METRIC_LEVEL = NONE", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN TASK pw_t", "METRIC_LEVEL|NONE|NONE|TASK|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                {"ALTER TASK pw_t SET METRIC_LEVEL = all, LOG_LEVEL = INFO", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN TASK pw_t", "METRIC_LEVEL|ALL|NONE|TASK|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                {"CREATE OR ALTER TASK pw_t2 SCHEDULE = '5 MINUTE' METRIC_LEVEL = ALL AS SELECT 1",
                    "Task PW_T2 successfully created.", ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN TASK pw_t2", "METRIC_LEVEL|ALL|NONE|TASK|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                {"CREATE OR REPLACE ALERT pw_a SCHEDULE = '5 MINUTE' IF (EXISTS (SELECT 1)) THEN SELECT 1",
                    "Alert PW_A successfully created.", ENGINE_ONLY},
                {"ALTER ALERT pw_a SET METRIC_LEVEL = ALL", DONE, ENGINE_ONLY},
                {"SHOW PARAMETERS LIKE 'METRIC_LEVEL' IN ALERT pw_a", "METRIC_LEVEL|ALL|NONE|ALERT|" + METRIC_ROW_TAIL,
                    ENGINE_ONLY},
                // A run takes no parameter, whatever its value.
                {"EXECUTE TASK pw_t USING METRIC_LEVEL = ALL",
                    "REFUSED SQL compilation error: | invalid property 'METRIC_LEVEL' for 'TASK'", ENGINE_ONLY},
                {"ALTER TASK pw_t SET LOG_LEVEL = ALL", SYNTAX + "32 unexpected 'ALL'.", ENGINE_ONLY},
                {"ALTER TASK pw_t SET COMMENT = ALL", SYNTAX + "30 unexpected 'ALL'.", ENGINE_ONLY},
                {"EXECUTE TASK pw_t USING CONFIG = ALL", SYNTAX + "33 unexpected 'ALL'.", ENGINE_ONLY},
            });
        } finally {
            engine.execute("DROP TASK IF EXISTS pw_t");
            engine.execute("DROP TASK IF EXISTS pw_t2");
            engine.execute("DROP ALERT IF EXISTS pw_a");
        }
    }

    /** What holds no METRIC_LEVEL reads the word and refuses the parameter as it refuses it with its other value. */
    @Test
    public void anotherLevelRefusesTheParameterNotTheWord() {
        engine.execute("CREATE OR REPLACE TABLE pw_tb (a INT)");
        engine.execute("CREATE OR REPLACE VIEW pw_v AS SELECT 1 a");
        engine.execute("CREATE OR REPLACE STAGE pw_st");
        engine.execute("CREATE OR REPLACE PIPE pw_pp AS COPY INTO pw_tb FROM @pw_st");
        final String warehouse = String.valueOf(engine.executeQuery(
            "SELECT COALESCE(CURRENT_WAREHOUSE(), 'COMPUTE_WH')").getRows().get(0).getValue(0));
        engine.execute("CREATE OR REPLACE DYNAMIC TABLE pw_dt TARGET_LAG = '1 minute' WAREHOUSE = " + warehouse
            + " AS SELECT a FROM pw_tb");
        final String[][] refusals = {
            {"ALTER TABLE pw_tb SET METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'TABLE'"},
            {"ALTER TABLE pw_tb SET COMMENT = 'c', METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'TABLE'"},
            {"CREATE OR REPLACE TABLE pw_tb2 (a INT) METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'TABLE'"},
            {"CREATE OR REPLACE TABLE pw_tb2 LIKE pw_tb METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'TABLE'"},
            {"CREATE OR REPLACE EVENT TABLE pw_ev METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'EVENT_TABLE'"},
            {"CREATE OR REPLACE SEQUENCE pw_sq METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'SEQUENCE'"},
            {"ALTER VIEW pw_v SET METRIC_LEVEL = ",
                "REFUSED SQL access control error: | Insufficient privileges to operate on view 'PW_V'."},
            {"ALTER DYNAMIC TABLE pw_dt SET METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | invalid property 'METRIC_LEVEL' for 'DYNAMIC_TABLE'"},
            {"ALTER PIPE pw_pp SET METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | invalid property 'METRIC_LEVEL' for 'PIPE'"},
            {"ALTER STAGE pw_st SET METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | invalid property 'METRIC_LEVEL' for 'STAGE'"},
            {"CREATE OR REPLACE STAGE pw_st2 METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | invalid property 'METRIC_LEVEL' for 'STAGE'"},
            {"COPY INTO pw_tb FROM @pw_st METRIC_LEVEL = ",
                "REFUSED SQL compilation error: | invalid parameter 'METRIC_LEVEL'"},
        };
        for (final String[] refusal : refusals) {
            assertEngineAnswer(refusal[1], refusal[0] + "NONE");
            assertEngineAnswer(refusal[1], refusal[0] + "ALL");
        }
        assertCells(new String[][] {
            {"CREATE OR REPLACE VIEW pw_v2 METRIC_LEVEL = ALL AS SELECT 1 a",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'VIEW'", ENGINE_ONLY},
            {"CREATE OR REPLACE DYNAMIC TABLE pw_dt2 TARGET_LAG = '1 minute' WAREHOUSE = " + warehouse
                    + " METRIC_LEVEL = ALL AS SELECT a FROM pw_tb",
                "REFUSED SQL compilation error: | cannot set parameter 'METRIC_LEVEL' at 'DYNAMIC_TABLE'", ENGINE_ONLY},
            // A session takes no parameter of the account alone, written as its word or as any other.
            {"ALTER SESSION SET SQL_TRACE_QUERY_TEXT = OFF",
                "REFUSED SQL compilation error: | invalid parameter 'SQL_TRACE_QUERY_TEXT'", ENGINE_ONLY},
            {"ALTER SESSION SET SQL_TRACE_QUERY_TEXT = ON",
                "REFUSED SQL compilation error: | invalid parameter 'SQL_TRACE_QUERY_TEXT'", ENGINE_ONLY},
            // A warehouse reads its own properties alone: the name is refused, whatever follows it.
            {"ALTER WAREHOUSE " + warehouse + " SET METRIC_LEVEL = NONE",
                SYNTAX + (21 + warehouse.length()) + " unexpected 'METRIC_LEVEL'.", ENGINE_ONLY},
            {"ALTER WAREHOUSE " + warehouse + " SET METRIC_LEVEL = ALL",
                SYNTAX + (21 + warehouse.length()) + " unexpected 'METRIC_LEVEL'.", ENGINE_ONLY},
        });
    }

    /** ALL and ON are values of the parameters that document them, and of no other name. */
    @Test
    public void theWordIsNoValueOfAnotherName() {
        engine.execute("CREATE OR REPLACE TABLE pw_tb (a INT)");
        engine.execute("CREATE OR REPLACE STAGE pw_st");
        assertCells(new String[][] {
            {"ALTER SESSION SET LOG_LEVEL = ALL", SYNTAX + "30 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER SESSION SET LOG_LEVEL = ON", SYNTAX + "30 unexpected 'ON'.", ENGINE_ONLY},
            {"ALTER SESSION SET QUERY_TAG = ALL", SYNTAX + "30 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER SESSION SET AUTOCOMMIT = ON", SYNTAX + "31 unexpected 'ON'.", ENGINE_ONLY},
            {"ALTER SESSION SET METRIC_LEVEL = ON", SYNTAX + "33 unexpected 'ON'.", ENGINE_ONLY},
            {"ALTER SESSION SET NOSUCH = ALL", SYNTAX + "27 unexpected 'ALL'.", ENGINE_ONLY},
            // A quoted name is no parameter's; the word quoted is a value like any other.
            {"ALTER SESSION SET \"METRIC_LEVEL\" = ALL", SYNTAX + "35 unexpected 'ALL'.", ENGINE_ONLY},
            // The word is one value: no part of a name, no item of a list, and nothing follows it but the next
            // assignment.
            {"ALTER SESSION SET METRIC_LEVEL = ALL.x", SYNTAX + "33 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER SESSION SET METRIC_LEVEL = x.ALL", SYNTAX + "35 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER SESSION SET METRIC_LEVEL = (ALL)", SYNTAX + "34 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER SESSION SET METRIC_LEVEL = ALL x", SYNTAX + "38 unexpected '<EOF>'.", ENGINE_ONLY},
            {"ALTER SESSION SET METRIC_LEVEL = ALL ALL", SYNTAX + "37 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER SESSION SET METRIC_LEVEL = = ALL", SYNTAX + "33 unexpected '='.", ENGINE_ONLY},
            // Before a parenthesis the word is the quantifier of a comparison, as it is where a column of the
            // parameter's name is compared.
            {"SELECT 1 FROM (SELECT 1 AS metric_level) WHERE metric_level = ALL (SELECT 1)", "1"},
            {"CREATE OR REPLACE TABLE pw_tb3 (a INT) CHANGE_TRACKING = ALL", SYNTAX + "57 unexpected 'ALL'.",
                ENGINE_ONLY},
            {"CREATE OR REPLACE TABLE pw_tb3 (a INT) COMMENT = ALL", SYNTAX + "49 unexpected 'ALL'.", ENGINE_ONLY},
            {"ALTER TABLE pw_tb SET CHANGE_TRACKING = ALL", SYNTAX + "40 unexpected 'ALL'.", ENGINE_ONLY},
            {"CREATE OR REPLACE DATABASE pw_db3 COMMENT = ALL", SYNTAX + "44 unexpected 'ALL'.", ENGINE_ONLY},
            {"CREATE OR REPLACE DATABASE pw_db3 LOG_LEVEL = ALL", SYNTAX + "46 unexpected 'ALL'.", ENGINE_ONLY},
            {"CREATE OR REPLACE DATABASE pw_db3 METRIC_LEVEL = (ALL)", SYNTAX + "49 unexpected '('.", ENGINE_ONLY},
            // ON is the account's parameter's word: a database reads it and refuses the parameter, as it does with
            // the parameter's other value, and reads it after no other name.
            {"CREATE OR REPLACE DATABASE pw_db3 SQL_TRACE_QUERY_TEXT = ON",
                "REFUSED SQL compilation error: | cannot set parameter 'SQL_TRACE_QUERY_TEXT' at 'DATABASE'",
                ENGINE_ONLY},
            {"CREATE OR REPLACE DATABASE pw_db3 SQL_TRACE_QUERY_TEXT = OFF",
                "REFUSED SQL compilation error: | cannot set parameter 'SQL_TRACE_QUERY_TEXT' at 'DATABASE'",
                ENGINE_ONLY},
            {"CREATE OR REPLACE DATABASE pw_db3 LOG_LEVEL = ON", SYNTAX + "46 unexpected 'ON'.", ENGINE_ONLY},
            {"COPY INTO pw_tb FROM @pw_st ON_ERROR = ALL", SYNTAX + "39 unexpected 'ALL'.", ENGINE_ONLY},
            {"CREATE OR REPLACE FILE FORMAT pw_ff TYPE = ALL", SYNTAX + "43 unexpected 'ALL'.", ENGINE_ONLY},
            {"CREATE OR REPLACE STAGE pw_st2 COMMENT = ALL", SYNTAX + "41 unexpected 'ALL'.", ENGINE_ONLY},
        });
    }

    /** A reserved word no parameter documents as a value is a syntax error at the word, as it was. */
    @Test
    public void aReservedWordNoParameterDocumentsStaysASyntaxError() {
        final String[] words = {"ANY", "AS", "BY", "CHECK", "COLUMN", "CONNECT", "CREATE", "CURRENT", "DELETE",
            "DISTINCT", "DROP", "ELSE", "EXISTS", "FOLLOWING", "FOR", "FROM", "GRANT", "GROUP", "HAVING", "IN",
            "INCREMENT", "INSERT", "INTERSECT", "INTO", "IS", "LIKE", "MINUS", "NOT", "OF", "OR", "ORDER", "QUALIFY",
            "REVOKE", "ROW", "ROWS", "SAMPLE", "SELECT", "SET", "SOME", "START", "TABLE", "THEN", "TO", "TRIGGER",
            "UNION", "UNIQUE", "UPDATE", "VALUES", "WHENEVER", "WHERE", "WITH"};
        for (final String word : words) {
            assertEngineAnswer(SYNTAX + "33 unexpected '" + word + "'.", "ALTER SESSION SET METRIC_LEVEL = " + word);
            assertEngineAnswer(SYNTAX + "49 unexpected '" + word + "'.",
                "CREATE OR REPLACE DATABASE pw_db4 METRIC_LEVEL = " + word);
        }
    }
}
