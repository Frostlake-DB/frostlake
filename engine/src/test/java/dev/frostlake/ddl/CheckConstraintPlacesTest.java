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
 * Where a CHECK constraint holds and where it may not be written (documented): a CREATE TABLE … AS SELECT enforces
 * the checks its column list declares, a check reads the table's own columns, a constraint added later takes no name
 * the table has, and CREATE OR ALTER TABLE, COPY INTO and a pipe refuse a check. The sentences of the refusals the
 * documentation gives no words for are the engine's own, so the class runs on the embedded engine.
 */
public class CheckConstraintPlacesTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void embeddedOnly() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the refusals' sentences are the engine's own");
    }

    @Override
    protected void setupTest() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("CREATE TABLE src (a INT, b INT)");
        engine.execute("INSERT INTO src VALUES (1, 1), (-5, 2)");
    }

    @Test
    public void aCtasEnforcesTheChecksOfItsColumnList() {
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.C_NAMED failed because CHECK constraint CK, which "
                + "requires that a > 0, was violated",
            "CREATE TABLE c_named (a INT, b INT, CONSTRAINT ck CHECK (a > 0)) AS SELECT a, b FROM src");
        assertAnswer("REFUSED SQL compilation error: | Object 'C_NAMED' does not exist or not authorized. Your primary "
                + "role <ROLE> must have at least one privilege granted on TABLE C_NAMED.", "SELECT * FROM c_named");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.C_OTHER failed because CHECK constraint CB, which "
                + "requires that b < 2, was violated",
            "CREATE TABLE test_db.test_schema.c_other (a INT, b INT CONSTRAINT cb CHECK (b < 2)) AS SELECT a, b FROM src");
        // A row the check holds for, and one it cannot judge, are written.
        assertAnswer("Table C_KEPT successfully created.",
            "CREATE TABLE c_kept (a INT, b INT, CONSTRAINT ck CHECK (a > 0)) AS SELECT a, b FROM src WHERE a > 0 "
                + "UNION ALL SELECT NULL, 3");
        assertAnswer("1|1 ;; null|3", "SELECT a, b FROM c_kept ORDER BY b");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.C_KEPT failed because CHECK constraint CK, which "
                + "requires that a > 0, was violated", "INSERT INTO c_kept VALUES (0, 0)");
    }

    @Test
    public void aReplacedTableStaysWhereTheCtasIsRefused() {
        engine.execute("CREATE TABLE c_old (a INT)");
        engine.execute("INSERT INTO c_old VALUES (7)");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.C_OLD failed because CHECK constraint CK, which "
                + "requires that a > 0, was violated",
            "CREATE OR REPLACE TABLE c_old (a INT, CONSTRAINT ck CHECK (a > 0)) AS SELECT a FROM src");
        assertAnswer("7", "SELECT a FROM c_old");
    }

    @Test
    public void aCheckReadsColumnsOfItsTable() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 52 | invalid identifier 'ZZ'",
            "CREATE TABLE c_unknown (a INT, CONSTRAINT ck CHECK (zz > 0))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 37 | invalid identifier 'ZZ'",
            "CREATE TABLE c_unknown (a INT CHECK (zz > 0))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 55 | invalid identifier 'ZZ'",
            "CREATE TABLE c_unknown (a INT, b INT, CHECK (a > 0 AND zz > b))");
        engine.execute("CREATE TABLE c_known (a INT, \"b c\" VARCHAR, v VARIANT)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 45 | invalid identifier 'ZZ'",
            "ALTER TABLE c_known ADD CONSTRAINT ck CHECK (zz > 0) ENABLE NOVALIDATE");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 54 | invalid identifier 'ZZ'",
            "ALTER TABLE c_known ADD COLUMN d INT CHECK (d > 0 AND zz > 0)");
        // A column of another case is another name.
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 31 | invalid identifier '\"a\"'",
            "ALTER TABLE c_known ADD CHECK (\"a\" > 0) ENABLE NOVALIDATE");
        assertAnswer("Statement executed successfully.", "ALTER TABLE c_known ADD CONSTRAINT ck CHECK (a IS NOT NULL "
            + "AND \"b c\" IN ('x', 'y') AND LENGTH(\"b c\") BETWEEN 1 AND 5 AND v:k::INT > 0 AND c_known.a <> 3) "
            + "ENABLE NOVALIDATE");
        assertAnswer("1", "INSERT INTO c_known SELECT 1, 'x', PARSE_JSON('{\"k\": 2}')");
        // The column a refused ADD COLUMN named is not there.
        assertAnswer("A|b c|V", "SELECT LISTAGG(column_name, '|') WITHIN GROUP (ORDER BY ordinal_position) FROM "
            + "information_schema.columns WHERE table_name = 'C_KNOWN'");
    }

    @Test
    public void anAddedConstraintTakesNoNameTheTableHas() {
        final String taken = "REFUSED SQL compilation error: | constraint 'K' already exists for table 'C_NAMES'";
        engine.execute("CREATE TABLE c_names (a INT, b INT)");
        assertAnswer("Statement executed successfully.",
            "ALTER TABLE c_names ADD CONSTRAINT k CHECK (a > 0) ENABLE NOVALIDATE");
        assertAnswer(taken, "ALTER TABLE c_names ADD CONSTRAINT k CHECK (a > 1) ENABLE NOVALIDATE");
        assertAnswer(taken, "ALTER TABLE c_names ADD CONSTRAINT k UNIQUE (b)");
        assertAnswer(taken, "ALTER TABLE c_names ADD COLUMN c INT CONSTRAINT k CHECK (c > 0)");
        assertAnswer(taken, "ALTER TABLE c_names ADD COLUMN c INT CONSTRAINT k UNIQUE");
        assertAnswer("Statement executed successfully.", "ALTER TABLE c_names ADD CONSTRAINT u UNIQUE (b)");
        assertAnswer("REFUSED SQL compilation error: | constraint 'U' already exists for table 'C_NAMES'",
            "ALTER TABLE c_names ADD CONSTRAINT u CHECK (b > 0) ENABLE NOVALIDATE");
        // Two columns of one statement take one name each.
        assertAnswer("REFUSED SQL compilation error: | constraint 'N' already exists for table 'C_NAMES'",
            "ALTER TABLE c_names ADD COLUMN c INT CONSTRAINT n CHECK (c > 0), d INT CONSTRAINT n CHECK (d > 0)");
        assertAnswer("A|B", "SELECT LISTAGG(column_name, '|') WITHIN GROUP (ORDER BY ordinal_position) FROM "
            + "information_schema.columns WHERE table_name = 'C_NAMES'");
        // The first check stands alone, and a name a dropped constraint had is free again.
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.C_NAMES failed because CHECK constraint K, which "
                + "requires that a > 0, was violated", "INSERT INTO c_names VALUES (0, 1)");
        assertAnswer("1", "INSERT INTO c_names VALUES (1, 1)");
        assertAnswer("Statement executed successfully.", "ALTER TABLE c_names DROP CONSTRAINT k");
        assertAnswer("Statement executed successfully.",
            "ALTER TABLE c_names ADD CONSTRAINT k CHECK (a > 1) ENABLE NOVALIDATE");
    }

    @Test
    public void createOrAlterTakesNoCheck() {
        final String refused = "REFUSED Unsupported feature 'CREATE OR ALTER TABLE with CHECK constraints'.";
        assertAnswer(refused, "CREATE OR ALTER TABLE c_alter (a INT CHECK (a > 0))");
        assertAnswer(refused, "CREATE OR ALTER TABLE c_alter (a INT, CONSTRAINT ck CHECK (a > 0))");
        assertAnswer("Table C_ALTER successfully created.", "CREATE OR ALTER TABLE c_alter (a INT)");
        assertAnswer(refused, "CREATE OR ALTER TABLE c_alter (a INT, b INT CHECK (b > 0))");
        assertAnswer("A", "SELECT LISTAGG(column_name, '|') WITHIN GROUP (ORDER BY ordinal_position) FROM "
            + "information_schema.columns WHERE table_name = 'C_ALTER'");
    }

    @Test
    public void aTableWithACheckIsLoadedByNoCopyAndNoPipe() {
        engine.execute("CREATE STAGE c_stage");
        stageLocalFile("c_stage", "rows.csv", "1\n2\n");
        engine.execute("CREATE TABLE c_load (a INT CHECK (a > 0))");
        engine.execute("CREATE TABLE c_free (a INT)");
        assertAnswer("REFUSED Unsupported feature 'COPY INTO on a table with CHECK constraints'.",
            "COPY INTO c_load FROM @c_stage");
        assertAnswer("REFUSED Unsupported feature 'CREATE PIPE on a table with CHECK constraints'.",
            "CREATE PIPE c_pipe AS COPY INTO c_load FROM @c_stage");
        assertAnswer("0", "SELECT COUNT(*) FROM c_load");
        assertAnswer("Pipe C_PIPE successfully created.", "CREATE PIPE c_pipe AS COPY INTO c_free FROM @c_stage");
        assertAnswer("2", "SELECT COUNT(*) FROM (SELECT $1 FROM @c_stage)");
        // Once the check is gone the table loads.
        engine.execute("CREATE TABLE c_later (a INT, CONSTRAINT ck CHECK (a > 0))");
        engine.execute("ALTER TABLE c_later DROP CONSTRAINT ck");
        engine.execute("COPY INTO c_later FROM @c_stage");
        assertAnswer("1 ;; 2", "SELECT a FROM c_later ORDER BY a");
    }
}
