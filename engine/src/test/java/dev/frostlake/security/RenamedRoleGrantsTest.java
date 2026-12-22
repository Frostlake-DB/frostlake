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

package dev.frostlake.security;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Locale;

/**
 * A renamed role stays granted to whom it was granted, stays the grantor of what it granted and stays the owner of
 * its objects; and two roles whose names differ only in case are two roles.
 */
public class RenamedRoleGrantsTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void actAsTheAccountsAdministrator() {
        actAsAdministrator();
    }

    @AfterEach
    public void dropTheRoles() {
        actAsAdministrator();
        for (final String role : new String[] {"rn1", "rn2", "rn3", "rn9", "\"ra\"", "\"rb\"",
                "\"r.n 9\"", "ra", "rb"}) {
            engine.execute("DROP ROLE IF EXISTS " + role);
        }
        engine.execute("DROP USER IF EXISTS rn_u");
    }

    private void actAs(final String user, final String role) {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser(user.toUpperCase(Locale.ROOT));
        engine.execute("USE ROLE " + role);
    }

    private void actAsAdministrator() {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser("SYSTEM");
        engine.setCurrentRole("ACCOUNTADMIN");
    }

    private void listed(final String show, final String columns, final String expected) {
        engine.execute(show);
        assertAnswer(expected, "SELECT " + columns + " FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) ORDER BY ALL");
    }

    @Test
    public void whoHeldTheRoleHoldsItUnderItsNewName() {
        engine.execute("CREATE ROLE rn1");
        engine.execute("CREATE ROLE rn2");
        engine.execute("CREATE USER rn_u");
        engine.execute("GRANT ROLE rn1 TO ROLE rn2");
        engine.execute("GRANT ROLE rn1 TO USER rn_u");
        assertAnswer("Statement executed successfully.", "ALTER ROLE rn1 RENAME TO rn9");
        listed("SHOW GRANTS TO ROLE rn2", "\"privilege\", \"granted_on\", \"name\", \"granted_by\"",
            "USAGE|ROLE|RN9|ACCOUNTADMIN");
        listed("SHOW GRANTS TO USER rn_u", "\"role\", \"granted_by\"", "RN9|ACCOUNTADMIN");
        listed("SHOW GRANTS OF ROLE rn9", "\"role\", \"granted_to\", \"grantee_name\"",
            "RN9|ROLE|RN2 ;; RN9|USER|RN_U");
        assertAnswer("Statement executed successfully.", "REVOKE ROLE rn9 FROM ROLE rn2");
        listed("SHOW GRANTS OF ROLE rn9", "\"role\", \"granted_to\", \"grantee_name\"", "RN9|USER|RN_U");
        // A new role of the old name is another role, which nobody holds.
        engine.execute("CREATE ROLE rn1");
        listed("SHOW GRANTS OF ROLE rn1", "\"role\", \"granted_to\", \"grantee_name\"", "");
    }

    @Test
    public void whatTheRoleHeldAndGrantedFollowsIt() {
        engine.execute("CREATE ROLE rn1");
        engine.execute("CREATE ROLE rn2");
        engine.execute("CREATE USER rn_u");
        engine.execute("GRANT ROLE rn1 TO USER rn_u");
        engine.execute("CREATE TABLE rn_t (a INT)");
        engine.execute("GRANT USAGE ON DATABASE test_db TO ROLE rn1");
        engine.execute("GRANT USAGE ON SCHEMA test_schema TO ROLE rn1");
        engine.execute("GRANT SELECT ON TABLE rn_t TO ROLE rn1 WITH GRANT OPTION");
        actAs("rn_u", "rn1");
        engine.execute("GRANT SELECT ON TABLE test_db.test_schema.rn_t TO ROLE rn2");
        actAsAdministrator();
        engine.execute("GRANT SELECT ON TABLE rn_t TO ROLE rn2");
        listed("SHOW GRANTS TO ROLE rn2", "\"privilege\", \"name\", \"granted_by\"",
            "SELECT|TEST_DB.TEST_SCHEMA.RN_T|ACCOUNTADMIN ;; "
                + "SELECT|TEST_DB.TEST_SCHEMA.RN_T|RN1");
        engine.execute("ALTER ROLE rn1 RENAME TO rn9");
        listed("SHOW GRANTS TO ROLE rn2", "\"privilege\", \"name\", \"granted_by\"",
            "SELECT|TEST_DB.TEST_SCHEMA.RN_T|ACCOUNTADMIN ;; "
                + "SELECT|TEST_DB.TEST_SCHEMA.RN_T|RN9");
        actAs("rn_u", "rn9");
        assertAnswer("", "SELECT * FROM test_db.test_schema.rn_t");
        actAsAdministrator();
        engine.execute("DROP ROLE rn9");
        listed("SHOW GRANTS TO ROLE rn2", "\"privilege\", \"name\", \"granted_by\"",
            "SELECT|TEST_DB.TEST_SCHEMA.RN_T|ACCOUNTADMIN");
    }

    @Test
    public void whatIsGrantedOnTheRoleFollowsIt() {
        engine.execute("CREATE ROLE rn1");
        engine.execute("CREATE ROLE rn2");
        engine.execute("CREATE ROLE \"ra\"");
        engine.execute("GRANT OWNERSHIP ON ROLE rn1 TO ROLE rn2");
        engine.execute("ALTER ROLE rn1 RENAME TO \"r.n 9\"");
        listed("SHOW GRANTS ON ROLE \"r.n 9\"", "\"privilege\", \"name\", \"grantee_name\"",
            "OWNERSHIP|r.n 9|RN2");
        engine.execute("GRANT ROLE \"r.n 9\" TO ROLE \"ra\"");
        engine.execute("ALTER ROLE \"r.n 9\" RENAME TO rn9");
        listed("SHOW GRANTS ON ROLE rn9", "\"privilege\", \"name\", \"grantee_name\"",
            "OWNERSHIP|RN9|RN2 ;; USAGE|RN9|ra");
        listed("SHOW GRANTS TO ROLE \"ra\"", "\"privilege\", \"name\"", "USAGE|RN9");
    }

    @Test
    public void aCycleOfQuotedNamesIsRefused() {
        engine.execute("CREATE ROLE \"ra\"");
        engine.execute("CREATE ROLE \"rb\"");
        engine.execute("CREATE ROLE ra");
        engine.execute("CREATE ROLE rb");
        assertAnswer("Statement executed successfully.", "GRANT ROLE \"ra\" TO ROLE \"rb\"");
        assertAnswer("REFUSED SQL execution error: Circular role grants not allowed. | Granting role \"rb\" to \"ra\" "
                + "would create a cycle.",
            "GRANT ROLE \"rb\" TO ROLE \"ra\"");
        assertAnswer("REFUSED SQL execution error: Circular role grants not allowed. | Granting role \"ra\" to \"ra\" "
                + "would create a cycle.",
            "GRANT ROLE \"ra\" TO ROLE \"ra\"");
        // The roles RA and RB are others, and close no loop.
        assertAnswer("Statement executed successfully.", "GRANT ROLE rb TO ROLE ra");
        assertAnswer("Statement executed successfully.", "GRANT ROLE \"ra\" TO ROLE ra");
        assertAnswer("REFUSED SQL execution error: Circular role grants not allowed. | Granting role RA to RB would "
                + "create a cycle.",
            "GRANT ROLE ra TO ROLE rb");
    }

    @Test
    public void aRoleTakesNoObjectOfItsNamesakeInAnotherCase() {
        engine.execute("CREATE ROLE \"ra\"");
        engine.execute("CREATE ROLE ra");
        engine.execute("CREATE TABLE rn_big (a INT)");
        engine.execute("CREATE TABLE rn_small (a INT)");
        engine.execute("GRANT OWNERSHIP ON TABLE rn_big TO ROLE ra");
        engine.execute("GRANT OWNERSHIP ON TABLE rn_small TO ROLE \"ra\"");
        engine.execute("ALTER ROLE \"ra\" RENAME TO rn9");
        listed("SHOW TABLES LIKE 'RN_%'", "\"name\", \"owner\"", "RN_BIG|RA ;; RN_SMALL|RN9");
        engine.execute("DROP ROLE rn9");
        listed("SHOW TABLES LIKE 'RN_%'", "\"name\", \"owner\"", "RN_BIG|RA ;; RN_SMALL|ACCOUNTADMIN");
    }

    @Test
    public void aSessionGoesOnActingWithTheRoleItRenames() {
        engine.execute("CREATE ROLE rn1");
        engine.execute("CREATE USER rn_u");
        engine.execute("GRANT ROLE rn1 TO USER rn_u");
        engine.execute("GRANT USAGE ON DATABASE test_db TO ROLE rn1");
        engine.execute("GRANT USAGE, CREATE TABLE ON SCHEMA test_schema TO ROLE rn1");
        engine.execute("GRANT CREATE ROLE ON ACCOUNT TO ROLE rn1");
        engine.execute("GRANT OWNERSHIP ON ROLE rn1 TO ROLE rn1 COPY CURRENT GRANTS");
        actAs("rn_u", "rn1");
        assertAnswer("Statement executed successfully.", "ALTER ROLE rn1 RENAME TO rn9");
        assertAnswer("RN9", "SELECT CURRENT_ROLE()");
        assertAnswer("Table RN_X successfully created.", "CREATE TABLE test_db.test_schema.rn_x (a INT)");
        actAsAdministrator();
        listed("SHOW TABLES LIKE 'RN_%'", "\"name\", \"owner\"", "RN_X|RN9");
    }

    @Test
    public void aRenameOntoATakenNameChangesNothing() {
        engine.execute("CREATE ROLE rn1");
        engine.execute("CREATE ROLE rn2");
        engine.execute("CREATE ROLE rn3");
        engine.execute("GRANT ROLE rn1 TO ROLE rn3");
        assertAnswer("REFUSED SQL compilation error: | Object 'RN2' already exists.",
            "ALTER ROLE rn1 RENAME TO rn2");
        assertAnswer("REFUSED SQL compilation error: | Role '\"rn1\"' does not exist or not authorized. Your primary "
                + "role <ROLE> must have at least one privilege granted on ROLE \"rn1\".",
            "ALTER ROLE \"rn1\" RENAME TO rn9");
        listed("SHOW GRANTS TO ROLE rn3", "\"privilege\", \"name\"", "USAGE|RN1");
    }
}
