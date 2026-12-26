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

/** CREATE TABLE's CONTACT clause, a database role described and an application's UPGRADE_AFTER. */
public class TableContactsClauseTest extends MeasuredCellsTestSupport {

    private static final String ERROR = "REFUSED SQL compilation error: | ";
    private static final String MISSING = ERROR + "Contact 'TEST_DB.TEST_SCHEMA.Y' does not exist or not authorized. "
        + "Your primary role <ROLE> must have at least one privilege granted on CONTACT TEST_DB.TEST_SCHEMA.Y.";

    @Test
    public void aMissingContactIsLookedForBeforeThePurpose() {
        assertAnswer(MISSING, "CREATE TABLE tcc (a INT) CONTACT (x = y)");
        assertAnswer(MISSING, "CREATE TABLE tcc (a INT) WITH CONTACT (x = y)");
        assertAnswer("0", "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'TCC'");
    }

    @Test
    public void theContactsAreAttachedByPurpose() {
        engine.execute("CREATE CONTACT tcc_c");
        assertEngineAnswer("REFUSED SQL compilation error: Invalid contact purpose. Valid purposes are: "
            + "ACCESS_APPROVAL, SUPPORT, STEWARD.", "CREATE TABLE tcc (a INT) CONTACT (x = tcc_c)");
        assertEngineAnswer("REFUSED Try to attach duplicate purposes to the object to create, domain TABLE.",
            "CREATE TABLE tcc (a INT) CONTACT (support = tcc_c, support = tcc_c)");
        engine.execute("CREATE TABLE tcc (a INT) CONTACT (support = tcc_c, 'steward' = tcc_c) COMMENT = 'c'");
        assertEquals("{SUPPORT=TEST_DB.TEST_SCHEMA.TCC_C, STEWARD=TEST_DB.TEST_SCHEMA.TCC_C}",
            engine.getCatalog().getDatabase("test_db").getSchema("test_schema")
                .getTable("TCC").getContacts().toString());
    }

    @Test
    public void contactStaysAPlainName() {
        assertAnswer("Table CONTACT successfully created.", "CREATE TABLE contact (contact INT)");
        assertEngineAnswer(ERROR + "syntax error line 1 at position 41 unexpected '<EOF>'.",
            "CREATE TABLE contact (a INT) WITH CONTACT");
    }

    @Test
    public void aDatabaseRoleIsDescribedByNone() {
        assertAnswer("REFUSED Unsupported feature 'TOK_DATABASE_ROLE'.", "EXPLAIN DESCRIBE DATABASE ROLE PUBLIC");
        assertEngineAnswer("REFUSED Unsupported feature 'TOK_DATABASE_ROLE'.", "DESCRIBE DATABASE ROLE test_db.r");
    }

    @Test
    public void anUpgradeInstantIsNoText() {
        assertEngineAnswer(ERROR + "invalid type ['2030-01-01'] for parameter 'UPGRADE_AFTER'",
            "ALTER APPLICATION x SET UPGRADE_AFTER = '2030-01-01'");
    }
}
