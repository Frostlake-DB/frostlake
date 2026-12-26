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
 * CHECK constraints and the columns they read (documented): a check over one column goes when the column is dropped, a
 * check over several keeps each of them, and a check written on an added column holds from then on.
 */
public class CheckConstraintColumnChangesTest extends MeasuredCellsTestSupport {

    @Test
    public void aDroppedColumnTakesItsOwnChecks() {
        engine.execute("CREATE TABLE cd (a INT CHECK (a > 0), b INT CHECK (b > 0), CONSTRAINT cd_b CHECK (b < 100))");
        engine.execute("INSERT INTO cd VALUES (1, 2)");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cd DROP COLUMN b");
        assertAnswer("1", "INSERT INTO cd VALUES (3)");
        assertAnswer("2|0", "UPDATE cd SET a = a + 1");
        assertAnswer("2 ;; 4", "SELECT a FROM cd ORDER BY a");
        assertAnswer("create or replace TABLE CD ( | \tA NUMBER(38,0), | \tcheck (a > 0) | );",
            "SELECT GET_DDL('TABLE', 'cd')");
        assertAnswer("a > 0", "SELECT check_clause FROM information_schema.check_constraints");
        // A new column of the name has none of them.
        engine.execute("ALTER TABLE cd ADD COLUMN b INT");
        assertAnswer("1", "INSERT INTO cd VALUES (5, -5)");
    }

    @Test
    public void aColumnACheckReadsBesideAnotherStays() {
        engine.execute("CREATE TABLE cm (a INT, b INT, c INT, CONSTRAINT cm_ab CHECK (a < b))");
        engine.execute("INSERT INTO cm VALUES (1, 2, 3)");
        assertAnswer("REFUSED SQL compilation error: Attempting to drop column B which is used in a multi-column "
                + "CHECK constraint CM_AB. Please drop the constraint before dropping the column.", "ALTER TABLE cm DROP COLUMN b");
        assertAnswer("REFUSED SQL compilation error: Attempting to drop column A which is used in a multi-column "
                + "CHECK constraint CM_AB. Please drop the constraint before dropping the column.", "ALTER TABLE cm DROP COLUMN c, a");
        assertAnswer("REFUSED SQL compilation error: Attempting to drop column B which is used in a multi-column "
                + "CHECK constraint CM_AB. Please drop the constraint before dropping the column.", "CREATE OR ALTER TABLE cm (a INT, c INT)");
        assertAnswer("1|2|3", "SELECT * FROM cm");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cm DROP COLUMN c");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cm DROP CONSTRAINT cm_ab");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cm DROP COLUMN b");
        assertAnswer("1", "SELECT * FROM cm");
    }

    @Test
    public void createOrAlterDropsAColumnWithItsCheck() {
        engine.execute("CREATE TABLE ca (a INT, b INT CHECK (b > 0))");
        assertAnswer("Statement executed successfully.", "CREATE OR ALTER TABLE ca (a INT)");
        assertAnswer("1", "INSERT INTO ca VALUES (1)");
    }

    @Test
    public void namesThatDifferInCaseAreColumnsOfTheirOwn() {
        engine.execute("CREATE TABLE cc (\"n\" INT, n INT CONSTRAINT cc_n CHECK (n > 0))");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cc DROP COLUMN \"n\"");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.CC failed because CHECK constraint CC_N, which "
                + "requires that n > 0, was violated", "INSERT INTO cc VALUES (-1)");
        engine.execute("CREATE TABLE cq (\"n\" INT, n INT CHECK (n > 0))");
        assertAnswer("Statement executed successfully.", "ALTER TABLE cq DROP COLUMN n");
        assertAnswer("1", "INSERT INTO cq VALUES (-1)");
    }

    @Test
    public void anAddedColumnBringsItsCheck() {
        engine.execute("CREATE TABLE ct (a INT)");
        engine.execute("INSERT INTO ct VALUES (1)");
        assertAnswer("REFUSED Operation on table CT failed because CHECK constraint CT_Y, which requires that y > 5, was "
                + "violated", "ALTER TABLE ct ADD COLUMN y INT DEFAULT 3 CONSTRAINT ct_y CHECK (y > 5)");
        assertAnswer("1", "SELECT * FROM ct");
        assertAnswer("Statement executed successfully.",
            "ALTER TABLE ct ADD COLUMN y INT DEFAULT 3 CONSTRAINT ct_y CHECK (y > 5) ENABLE NOVALIDATE");
        assertAnswer("1|3", "SELECT * FROM ct");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.CT failed because CHECK constraint CT_Y, which "
                + "requires that y > 5, was violated", "INSERT INTO ct VALUES (2, 1)");
        assertAnswer("1", "INSERT INTO ct VALUES (2, 6)");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.CT failed because CHECK constraint CT_Y, which "
                + "requires that y > 5, was violated", "UPDATE ct SET y = 4 WHERE a = 2");
        assertAnswer("create or replace TABLE CT ( | 	A NUMBER(38,0), | 	Y NUMBER(38,0) DEFAULT 3, | 	constraint "
                + "CT_Y check (y > 5) | );", "SELECT GET_DDL('TABLE', 'ct')");
        assertAnswer("Statement executed successfully.", "ALTER TABLE ct ADD COLUMN z INT CONSTRAINT ct_z CHECK (z > 0) "
            + "ENABLE VALIDATE, w INT CONSTRAINT ct_w CHECK (w > 0)");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.CT failed because CHECK constraint CT_Z, which "
                + "requires that z > 0, was violated", "INSERT INTO ct VALUES (2, 6, 0, 1)");
        assertAnswer("REFUSED Operation on table TEST_DB.TEST_SCHEMA.CT failed because CHECK constraint CT_W, which "
                + "requires that w > 0, was violated", "INSERT INTO ct VALUES (2, 6, 3, 0)");
        assertAnswer("1", "INSERT INTO ct VALUES (2, 6, 3, 1)");
        assertAnswer("Statement executed successfully.", "ALTER TABLE ct DROP CONSTRAINT ct_y");
        assertAnswer("1", "INSERT INTO ct VALUES (2, 1, 3, 1)");
    }

    @Test
    public void anInlineCheckReadsItsOwnColumnAlone() {
        final String refused = "REFUSED SQL compilation error: | Cannot specify more than one referencing column for inline constraints | ";
        engine.execute("CREATE TABLE ci (a INT)");
        assertAnswer(refused, "ALTER TABLE ci ADD COLUMN b INT CHECK (b > a)");
        assertAnswer(refused, "ALTER TABLE ci ADD COLUMN b INT CHECK (a > 0)");
        assertAnswer(refused, "CREATE TABLE cj (a INT, b INT CHECK (b > a))");
        assertAnswer(refused, "CREATE TABLE cj (a INT, b INT CONSTRAINT z CHECK (a > 0))");
        assertAnswer("Statement executed successfully.", "ALTER TABLE ci ADD COLUMN b INT CHECK (1 = 1)");
    }

    @Test
    public void thePropertiesOfACheckDecideWhetherItIsKept() {
        final String[][] properties = {{"DISABLE", "1"}, {"ENABLE", null}, {"ENFORCED", null}, {"DISABLE NOVALIDATE", "1"},
            {"RELY", null}, {"NORELY", null}, {"DISABLE VALIDATE", "1"}, {"DEFERRABLE", "1"},
            {"INITIALLY DEFERRED", null}, {"NOT ENFORCED", "1"}, {"NOT ENFORCED RELY", "1"}, {"ENABLE VALIDATE", null}};
        for (final String[] property : properties) {
            engine.execute("CREATE OR REPLACE TABLE cp (a INT CONSTRAINT k CHECK (a > 0) " + property[0] + ")");
            assertAnswer(property[1] != null ? property[1] : "REFUSED Operation on table TEST_DB.TEST_SCHEMA.CP failed "
                + "because CHECK constraint K, which requires that a > 0, was violated", "INSERT INTO cp VALUES (-1)");
        }
        final String conflict = "REFUSED SQL compilation error: | Conflicting constraint properties";
        assertAnswer(conflict, "CREATE TABLE cx (a INT CHECK (a > 0) ENABLE NOT ENFORCED)");
        assertAnswer(conflict, "CREATE TABLE cx (a INT, CHECK (a > 0) NOT ENFORCED ENABLE)");
    }

    @Test
    public void aCheckAddedToATableSaysNovalidate() {
        engine.execute("CREATE TABLE cz (a INT)");
        for (final String property : new String[] {"", " DISABLE", " ENABLE", " ENFORCED", " NOT ENFORCED", " ENABLE VALIDATE"}) {
            assertAnswer("REFUSED ALTER TABLE ADD CHECK is not supported with ENABLE VALIDATE (you may specify ENABLE "
                + "NOVALIDATE instead).", "ALTER TABLE cz ADD CHECK (a > 0)" + property);
        }
        engine.execute("ALTER TABLE cz ADD CHECK (a > 0) DISABLE NOVALIDATE");
        assertAnswer("1", "INSERT INTO cz VALUES (-1)");
        engine.execute("ALTER TABLE cz ADD CONSTRAINT k CHECK (a > 0) ENABLE NOVALIDATE RELY");
        assertAnswer("create or replace TABLE CZ ( | \tA NUMBER(38,0), | \tconstraint K check (a > 0) | );",
            "SELECT GET_DDL('TABLE', 'cz')");
    }
}
