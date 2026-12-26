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
 * An ALTER TABLE reaches the column, and a rename the schema, of exactly the name written, beside another whose name
 * differs only in case.
 */
public class AlterBesideCaseNamesakeTest extends MeasuredCellsTestSupport {

    @Test
    public void aTypeChangeJudgesTheColumnItNames() {
        engine.execute("CREATE TABLE cn (\"a\" INT, a INT)");
        engine.execute("INSERT INTO cn VALUES (1, 123456)");
        assertAnswer("REFUSED SQL compilation error: cannot change column A from type NUMBER(38,0) to NUMBER(3,0) "
                + "because some existing values cannot be represented using precision 3 instead of precision 38. "
                + "| ",
            "ALTER TABLE cn ALTER COLUMN a SET DATA TYPE NUMBER(3, 0)");
        assertAnswer("Statement executed successfully.",
            "ALTER TABLE cn ALTER COLUMN \"a\" SET DATA TYPE NUMBER(3, 0)");
        assertShape("a:NUMBER(3,0), A:NUMBER(38,0)", "SELECT * FROM cn");
        engine.execute("CREATE TABLE cp (\"a\" INT, a INT)");
        engine.execute("INSERT INTO cp VALUES (123456, 1)");
        assertAnswer("REFUSED SQL compilation error: cannot change column A from type NUMBER(38,0) to NUMBER(3,0) "
                + "because some existing values cannot be represented using precision 3 instead of precision 38. "
                + "| ",
            "ALTER TABLE cp ALTER COLUMN \"a\" SET DATA TYPE NUMBER(3, 0)");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cp ALTER COLUMN a SET DATA TYPE NUMBER(3, 0)");
        assertAnswer("123456|1", "SELECT * FROM cp");
    }

    @Test
    public void anotherColumnChangeJudgesTheColumnItNames() {
        engine.execute("CREATE TABLE cz (\"a\" INT, a INT)");
        engine.execute("INSERT INTO cz VALUES (1, NULL)");
        assertAnswer("REFUSED SQL compilation error: | Column 'A' contains null values. Not null constraint cannot "
                + "be added. | ",
            "ALTER TABLE cz ALTER COLUMN a SET NOT NULL");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cz ALTER COLUMN \"a\" SET NOT NULL");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cz ALTER COLUMN a COMMENT 'big'");
        engine.execute("DESCRIBE TABLE cz");
        assertAnswer("a|N|null ;; A|Y|big", "SELECT \"name\", \"null?\", \"comment\" FROM "
            + "TABLE(RESULT_SCAN(LAST_QUERY_ID()))");
    }

    @Test
    public void aTableMovesToTheSchemaOfExactlyTheName() {
        engine.execute("CREATE SCHEMA s2");
        engine.execute("CREATE SCHEMA \"s2\"");
        engine.execute("CREATE TABLE s2.t (a INT)");
        engine.execute("INSERT INTO s2.t VALUES (1)");
        engine.execute("CREATE TABLE \"s2\".taken (a INT)");
        assertAnswer("REFUSED SQL compilation error: | Object '\"s2\".TAKEN' already exists.",
            "ALTER TABLE s2.t RENAME TO \"s2\".taken");
        assertAnswer("Statement executed successfully.", "ALTER TABLE s2.t RENAME TO \"s2\".t9");
        assertAnswer("1", "SELECT a FROM \"s2\".t9");
        assertAnswer("REFUSED SQL compilation error: | Object 'TEST_DB.S2.T9' does not exist or not authorized. Your "
                + "primary role <ROLE> must have at least one privilege granted on TABLE TEST_DB.S2.T9.",
            "SELECT a FROM s2.t9");
        assertAnswer("Statement executed successfully.", "ALTER TABLE \"s2\".t9 RENAME TO s2.taken");
        assertAnswer("1", "SELECT a FROM s2.taken");
        assertAnswer("", "SELECT a FROM \"s2\".taken");
        engine.execute("CREATE SCHEMA s3");
        assertAnswer("REFUSED SQL compilation error: | Schema 'TEST_DB.\"s3\"' does not exist or not authorized. "
                + "Your primary role <ROLE> must have USAGE or any other privilege granted on SCHEMA "
                + "TEST_DB.\"s3\".",
            "ALTER TABLE s2.taken RENAME TO \"s3\".t");
        assertAnswer("1", "SELECT a FROM s2.taken");
    }

    @Test
    public void aViewMovesToTheSchemaOfExactlyTheName() {
        engine.execute("CREATE SCHEMA s2");
        engine.execute("CREATE SCHEMA \"s2\"");
        engine.execute("CREATE VIEW s2.v AS SELECT 1 AS a");
        assertAnswer("Statement executed successfully.", "ALTER VIEW s2.v RENAME TO \"s2\".v9");
        assertAnswer("1", "SELECT a FROM \"s2\".v9");
        assertAnswer("REFUSED SQL compilation error: | Object 'TEST_DB.S2.V9' does not exist or not authorized. Your "
                + "primary role <ROLE> must have at least one privilege granted on TABLE TEST_DB.S2.V9.",
            "SELECT a FROM s2.v9");
    }
}
