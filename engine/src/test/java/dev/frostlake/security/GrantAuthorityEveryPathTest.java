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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who may grant and revoke, on every form of GRANT and REVOKE, as Snowflake's GRANT and REVOKE pages put it: a
 * privilege on an object is granted by its owner, by a role holding it WITH GRANT OPTION, or by MANAGE GRANTS; a bulk
 * grant asks that of every object it reaches and passes over the objects it may not grant on, counting only the
 * others (live-verified); a bulk OWNERSHIP grant is refused instead; a future grant and a privilege on the account
 * ask MANAGE GRANTS; a role or a database role is granted by its owner or by MANAGE GRANTS; a REVOKE takes back only
 * the grants its role made unless it holds MANAGE GRANTS. The administrative roles decide every grant.
 */
public class GrantAuthorityEveryPathTest {

    private static final String NOT_GRANTED = "Grant not executed: Insufficient privileges.";

    private DatabaseEngine engine;
    private String systemRole;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        systemRole = engine.getSessionContext().getCurrentRole();
        engine.execute("CREATE DATABASE db");
        engine.execute("USE DATABASE db");
        engine.execute("USE SCHEMA PUBLIC");
        engine.execute("CREATE ROLE own");
        engine.execute("CREATE ROLE rv");
        engine.execute("CREATE USER uo");
        engine.execute("CREATE USER victim");
        engine.execute("GRANT ROLE own TO USER uo");
        engine.execute("GRANT ROLE rv TO USER victim");
        engine.execute("GRANT USAGE ON DATABASE db TO ROLE own");
        engine.execute("GRANT USAGE ON SCHEMA db.public TO ROLE own");
        engine.execute("GRANT USAGE ON DATABASE db TO ROLE rv");
        engine.execute("GRANT USAGE ON SCHEMA db.public TO ROLE rv");
        engine.execute("CREATE TABLE t (id INT)");
        engine.execute("INSERT INTO t VALUES (42)");
        engine.execute("GRANT SELECT ON TABLE t TO ROLE rv");
        engine.execute("CREATE DATABASE ROLE dr");
        engine.execute("GRANT SELECT ON TABLE t TO DATABASE ROLE dr");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** The session as a user with only one role active. */
    private void as(final String user, final String role) {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser(user);
        engine.setCurrentRole(role);
    }

    /** The session as the engine's own user and role again, which may grant and revoke anything. */
    private void asSystem() {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser("SYSTEM");
        engine.setCurrentRole(systemRole);
    }

    /** The refusal of a relation the active role holds no privilege on, which it does not know to be there. */
    private static String hidden(final String name, final String role) {
        return "SQL compilation error:\nObject '" + name + "' does not exist or not authorized. Your primary role " + role
            + " or one of your secondary roles must have at least one privilege granted on TABLE " + name + ".";
    }

    /** The refusal of a GRANT or a REVOKE on a table the active role OWN does not know to be there. */
    private static final String NO_TABLE = "SQL compilation error:\nTable 'T' does not exist or not authorized. Your"
        + " primary role OWN or one of your secondary roles must have at least one privilege granted on TABLE T.";

    /** The refusal of a REVOKE the active role has no right to make, for the one it would take from. */
    private static String notRevoked(final String holder) {
        return "Revoke not executed: Insufficient privileges.\nSome requested grants were unchanged. If this result was"
            + " unexpected, run 'SHOW GRANTS TO " + holder + "' to review the current grants and their grantors.";
    }

    /** The refusal of a future grant by a role that does not decide every grant. */
    private String needsManageGrants(final String container) {
        return "SQL access control error:\nInsufficient privileges to operate on " + container + ". Your primary role OWN"
            + " or one of your secondary roles must have MANAGE GRANTS granted on ACCOUNT "
            + engine.getCatalog().getAccountLocator() + ".";
    }

    /** Asserts that {@code sql} is refused with exactly {@code expected}. */
    private void refused(final String expected, final String sql) {
        assertEquals(expected, assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql).getMessage(), sql);
    }

    private String status(final String sql) {
        final ResultSet result = engine.executeQuery(sql);
        return String.valueOf(result.getRows().get(0).getValue(0));
    }

    @Test
    public void aBulkGrantAsksForEachObjectItReaches() {
        as("uo", "own");
        refused(hidden("T", "OWN"), "SELECT * FROM t");
        refused(NO_TABLE, "GRANT SELECT ON TABLE t TO ROLE own");
        assertEquals("Statement executed successfully. 0 objects affected.",
            status("GRANT ALL ON ALL TABLES IN SCHEMA db.public TO ROLE own"));
        assertEquals("Statement executed successfully. 0 objects affected.",
            status("GRANT SELECT ON ALL TABLES IN DATABASE db TO ROLE own"));
        refused(NOT_GRANTED,
            "GRANT OWNERSHIP ON ALL TABLES IN SCHEMA db.public TO ROLE own COPY CURRENT GRANTS");
        refused(hidden("T", "OWN"), "SELECT * FROM t");
    }

    @Test
    public void aBulkGrantOverOnlyItsOwnObjectsPasses() {
        asSystem();
        engine.execute("GRANT CREATE TABLE ON SCHEMA db.public TO ROLE own");
        engine.execute("CREATE SCHEMA mine");
        engine.execute("GRANT OWNERSHIP ON SCHEMA db.mine TO ROLE own");
        as("uo", "own");
        engine.execute("CREATE TABLE db.mine.m (id INT)");
        assertEquals("Statement executed successfully. 1 objects affected.",
            status("GRANT SELECT ON ALL TABLES IN SCHEMA db.mine TO ROLE rv"));
        engine.execute("GRANT SELECT ON TABLE db.mine.m TO ROLE rv");
        assertEquals("Statement executed successfully. 1 objects affected.",
            status("GRANT INSERT ON ALL TABLES IN DATABASE db TO ROLE rv"));
        asSystem();
        assertEquals("DB.MINE.M", status("SHOW GRANTS TO ROLE rv ->> SELECT LISTAGG(\"name\", ',') FROM $1"
            + " WHERE \"privilege\" = 'INSERT'"));
    }

    @Test
    public void aRoleIsGrantedByItsOwnerOrManageGrants() {
        as("uo", "own");
        refused(NOT_GRANTED, "GRANT ROLE ACCOUNTADMIN TO ROLE own");
        refused(NOT_GRANTED, "GRANT ROLE SYSADMIN TO USER uo");
        refused(NOT_GRANTED, "GRANT ROLE rv TO USER uo");
        refused("SQL access control error:\nRequested role 'SYSADMIN' is not assigned to the executing user."
            + "  Specify another role to activate.", "USE ROLE SYSADMIN");
        asSystem();
        engine.execute("GRANT CREATE ROLE ON ACCOUNT TO ROLE own");
        as("uo", "own");
        engine.execute("CREATE ROLE sub");
        engine.execute("GRANT ROLE sub TO USER victim");
        engine.execute("REVOKE ROLE sub FROM USER victim");
        refused(NOT_GRANTED, "GRANT ROLE ACCOUNTADMIN TO ROLE sub");
    }

    @Test
    public void aPrivilegeOnTheAccountAsksManageGrants() {
        as("uo", "own");
        refused(NOT_GRANTED, "GRANT MANAGE GRANTS ON ACCOUNT TO ROLE own");
        refused(NOT_GRANTED, "GRANT CREATE DATABASE ON ACCOUNT TO ROLE own");
        refused(notRevoked("ROLE RV"), "REVOKE CREATE DATABASE ON ACCOUNT FROM ROLE rv");
    }

    @Test
    public void aFutureGrantAsksManageGrants() {
        as("uo", "own");
        refused(needsManageGrants("DATABASE 'DB'"),
            "GRANT SELECT ON FUTURE TABLES IN DATABASE db TO ROLE own");
        refused(needsManageGrants("SCHEMA 'PUBLIC'"),
            "GRANT SELECT ON FUTURE TABLES IN SCHEMA db.public TO ROLE own");
        refused(needsManageGrants("SCHEMA 'PUBLIC'"),
            "REVOKE SELECT ON FUTURE TABLES IN SCHEMA db.public FROM ROLE rv");
        asSystem();
        engine.execute("CREATE TABLE later (id INT)");
        as("uo", "own");
        refused(hidden("LATER", "OWN"), "SELECT * FROM later");
    }

    @Test
    public void aDatabaseRoleIsGrantedByItsOwnerOrManageGrants() {
        as("uo", "own");
        refused(NOT_GRANTED, "GRANT DATABASE ROLE db.dr TO ROLE own");
        refused(notRevoked("ROLE OWN"), "REVOKE DATABASE ROLE db.dr FROM ROLE own");
        refused(hidden("T", "OWN"), "SELECT * FROM t");
    }

    @Test
    public void aRevokeTakesBackOnlyTheGrantsItsRoleMade() {
        as("uo", "own");
        refused(NO_TABLE, "REVOKE SELECT ON TABLE t FROM ROLE rv");
        asSystem();
        engine.execute("GRANT REFERENCES ON TABLE t TO ROLE own");
        as("uo", "own");
        assertEquals("Statement executed successfully. 0 objects affected.",
            status("REVOKE SELECT ON TABLE t FROM ROLE rv"));
        assertEquals("Statement executed successfully. 0 objects affected.",
            status("REVOKE SELECT ON ALL TABLES IN SCHEMA db.public FROM ROLE rv"));
        refused(notRevoked("USER VICTIM"), "REVOKE ROLE rv FROM USER victim");
        as("victim", "rv");
        assertEquals(1, engine.executeQuery("SELECT * FROM t").getRowCount());
    }

    @Test
    public void manageGrantsDecidesEveryGrant() {
        asSystem();
        engine.execute("GRANT MANAGE GRANTS ON ACCOUNT TO ROLE own");
        as("uo", "own");
        engine.execute("GRANT SELECT ON TABLE t TO ROLE own");
        assertEquals(1, engine.executeQuery("SELECT * FROM t").getRowCount());
        engine.execute("GRANT ROLE rv TO USER uo");
        engine.execute("GRANT SELECT ON FUTURE TABLES IN SCHEMA db.public TO ROLE rv");
        assertEquals("Statement executed successfully. 1 objects affected.",
            status("REVOKE SELECT ON TABLE t FROM ROLE rv"));
    }

    @Test
    public void aGrantOptionPassesOnThatPrivilegeAlone() {
        asSystem();
        engine.execute("GRANT SELECT ON TABLE t TO ROLE own WITH GRANT OPTION");
        engine.execute("CREATE ROLE rv2");
        as("uo", "own");
        engine.execute("GRANT SELECT ON TABLE t TO ROLE rv2");
        refused(NOT_GRANTED, "GRANT INSERT ON TABLE t TO ROLE rv2");
        refused(NOT_GRANTED, "GRANT SELECT, INSERT ON TABLE t TO ROLE rv2");
        asSystem();
        final ResultSet grants = engine.executeQuery("SHOW GRANTS TO ROLE rv2");
        boolean select = false;
        boolean insert = false;
        for (int i = 0; i < grants.getRowCount(); i++) {
            final String privilege = String.valueOf(grants.getRows().get(i).getValue(1));
            select = select || "SELECT".equals(privilege);
            insert = insert || "INSERT".equals(privilege);
        }
        assertTrue(select);
        assertFalse(insert);
    }
}
