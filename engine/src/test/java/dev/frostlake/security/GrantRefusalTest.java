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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A GRANT and a REVOKE the role has no right to make are refused in words of their own, neither naming the privilege
 * that is missing; a future grant names MANAGE GRANTS; and on an object the role holds no privilege on both find none
 * (live-verified).
 */
public class GrantRefusalTest extends UnprivilegedRoleTestSupport {

    @BeforeEach
    public void createObjects() {
        prepare("CREATE TABLE t (a INT)", "CREATE TABLE h (a INT)", "CREATE SEQUENCE hs", "CREATE STAGE hst",
            "CREATE FUNCTION hfn() RETURNS INT AS '1'", "CREATE WAREHOUSE w", "CREATE DATABASE ROLE d.d1",
            "GRANT SELECT ON TABLE t TO ROLE r1");
    }

    @Test
    public void aGrantWithoutTheRightIsNotExecuted() {
        for (final String sql : new String[] {
            "GRANT SELECT ON TABLE t TO ROLE PUBLIC", "GRANT ALL ON TABLE t TO ROLE PUBLIC",
            "GRANT OWNERSHIP ON TABLE t TO ROLE PUBLIC", "GRANT USAGE ON SCHEMA d.s TO ROLE PUBLIC",
            "GRANT USAGE ON DATABASE d TO ROLE PUBLIC", "GRANT USAGE ON WAREHOUSE w TO ROLE PUBLIC",
            "GRANT CREATE DATABASE ON ACCOUNT TO ROLE PUBLIC", "GRANT ROLE r1 TO ROLE PUBLIC",
            "GRANT DATABASE ROLE d.d1 TO ROLE r1",
        }) {
            assertEquals("Grant not executed: Insufficient privileges.", refusal(sql), sql);
        }
    }

    @Test
    public void aRevokeWithoutTheRightPointsAtTheHoldersGrants() {
        assertEquals("Revoke not executed: Insufficient privileges.\nSome requested grants were unchanged. If this "
            + "result was unexpected, run 'SHOW GRANTS TO ROLE ACCOUNTADMIN' to review the current grants and their "
            + "grantors.", refusal("REVOKE ROLE r1 FROM ROLE ACCOUNTADMIN"));
    }

    @Test
    public void aRevokeOnAnObjectTheRoleKnowsTakesBackWhatItMay() {
        run("REVOKE SELECT ON TABLE t FROM ROLE r1");
        assertEquals("0", scalar("SELECT COUNT(*) FROM t"));
    }

    @Test
    public void aHiddenObjectIsNotThereToGrantOn() {
        assertHidden("Table", "TABLE", "H", "GRANT SELECT ON TABLE h TO ROLE PUBLIC");
        assertHidden("Table", "TABLE", "H", "REVOKE SELECT ON TABLE h FROM ROLE r1");
        assertHidden("Sequence", "SEQUENCE", "D.S.HS", "GRANT USAGE ON SEQUENCE hs TO ROLE PUBLIC");
        assertHidden("Stage", "STAGE", "D.S.HST", "GRANT READ ON STAGE hst TO ROLE PUBLIC");
        assertHidden("Function", "FUNCTION", "D.S.HFN", "GRANT USAGE ON FUNCTION hfn() TO ROLE PUBLIC");
    }

    @Test
    public void manageGrantsGrantsOnAHiddenObject() {
        prepare("GRANT MANAGE GRANTS ON ACCOUNT TO ROLE r1");
        run("GRANT SELECT ON TABLE h TO ROLE r1");
        assertEquals("0", scalar("SELECT COUNT(*) FROM h"));
    }

    @Test
    public void aFutureGrantNamesManageGrants() {
        final String account = engine.getCatalog().getAccountLocator();
        assertEquals("SQL access control error:\nInsufficient privileges to operate on SCHEMA 'S'. Your primary role R1 "
            + "must have MANAGE GRANTS granted on ACCOUNT " + account + ".",
            refusal("GRANT SELECT ON FUTURE TABLES IN SCHEMA d.s TO ROLE PUBLIC"));
        run("GRANT SELECT ON ALL TABLES IN SCHEMA d.s TO ROLE PUBLIC");
    }

    @Test
    public void aDatabaseRoleGrantedToItselfIsACycle() {
        asSystem();
        assertEquals("SQL execution error: Circular role grants not allowed.\nGranting role D.D1 to D.D1 would create a "
            + "cycle.", refusal("GRANT DATABASE ROLE d.d1 TO DATABASE ROLE d.d1"));
    }
}
