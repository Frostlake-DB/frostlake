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

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Statements that an administrator of the account or the holder of an authority over grants makes: replication of a
 * database, caller grants, a database role given to another one, and a grant on a user. A role without that right is
 * refused and nothing changes; with it the same statement goes through. Engine only: the live account allows no
 * CREATE ROLE or GRANT.
 */
public class AccountAuthorityTest extends UnprivilegedRoleTestSupport {

    @Test
    public void replicationIsAnAdministratorsToEnableAndDisable() {
        prepare("GRANT MODIFY ON DATABASE d TO ROLE r1");
        final String listed = "SHOW REPLICATION DATABASES";
        assertNeedsAdministrator("ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS o.a");
        assertNeedsAdministrator("ALTER DATABASE d PRIMARY");
        asSystem();
        assertEquals(0, query(listed).getRows().size());
        run("GRANT ROLE ACCOUNTADMIN TO USER u");
        as("ACCOUNTADMIN");
        run("ALTER DATABASE d ENABLE REPLICATION TO ACCOUNTS o.a");
        assertEquals("Database 'D' is not a secondary database.", refusal("ALTER DATABASE d PRIMARY"));
        asSystem();
        assertEquals(1, query(listed).getRows().size());
        as("R1");
        assertNeedsAdministrator("ALTER DATABASE d DISABLE REPLICATION TO ACCOUNTS o.a");
    }

    @Test
    public void aSecondaryDatabaseIsAnAdministratorsToCreateAndItsOwnersToRefresh() {
        prepare("GRANT CREATE DATABASE ON ACCOUNT TO ROLE r1");
        assertNeedsAdministrator("CREATE DATABASE sec AS REPLICA OF o.a.x");
        asSystem();
        assertEquals(0, query("SHOW DATABASES LIKE 'SEC'").getRows().size());
        prepare("CREATE DATABASE sec AS REPLICA OF o.a.x", "GRANT USAGE ON DATABASE sec TO ROLE r1");
        assertNeeds("OWNERSHIP", "DATABASE", "SEC", "SEC", "ALTER DATABASE sec REFRESH");
        prepare("GRANT OWNERSHIP ON DATABASE sec TO ROLE r1 REVOKE CURRENT GRANTS");
        // The owner is past the privilege, and meets the primary's account, which nothing knows here.
        assertEquals("Secondary database 'SEC' cannot be refreshed: the account of its primary 'O.A.X' is not known to "
            + "this account.", refusal("ALTER DATABASE sec REFRESH"));
    }

    @Test
    public void callerGrantsAskManageCallerGrants() {
        prepare("CREATE TABLE t (a INT)", "GRANT SELECT ON TABLE t TO ROLE r1",
            "GRANT CALLER SELECT ON TABLE t TO ROLE r1");
        final String refused = "Cannot grant or revoke caller grants: requires MANAGE CALLER GRANTS on the account "
            + "(ACCOUNTADMIN holds it)";
        final String listed = "SHOW CALLER GRANTS TO ROLE r1";
        final String revoke = "REVOKE CALLER SELECT ON TABLE t FROM ROLE r1";
        assertEquals(refused, refusal("GRANT CALLER INSERT ON TABLE t TO ROLE r1"));
        assertEquals(refused, refusal(revoke));
        asSystem();
        assertEquals(1, query(listed).getRows().size());
        prepare("GRANT MANAGE CALLER GRANTS ON ACCOUNT TO ROLE r1");
        run(revoke);
        asSystem();
        assertEquals(0, query(listed).getRows().size());
    }

    @Test
    public void aDatabaseRoleIsItsOwnersToGive() {
        prepare("CREATE DATABASE ROLE d.dr", "CREATE DATABASE ROLE d.holder", "GRANT DATABASE ROLE d.dr TO ROLE r1");
        final String sql = "GRANT DATABASE ROLE d.dr TO DATABASE ROLE d.holder";
        final String listed = "SHOW GRANTS TO DATABASE ROLE d.holder";
        assertEquals("Grant not executed: Insufficient privileges.", refusal(sql));
        asSystem();
        final int before = query(listed).getRows().size();
        prepare("GRANT OWNERSHIP ON DATABASE ROLE d.dr TO ROLE r1 COPY CURRENT GRANTS");
        run(sql);
        asSystem();
        assertEquals(before + 1, query(listed).getRows().size());
    }

    @Test
    public void aPrivilegeOnAUserIsItsOwnersToGive() {
        prepare("CREATE USER target", "CREATE ROLE r2", "GRANT MONITOR ON USER target TO ROLE r1");
        final String sql = "GRANT MONITOR ON USER target TO ROLE r2";
        final String listed = "SHOW GRANTS TO ROLE r2";
        assertEquals("Grant not executed: Insufficient privileges.", refusal(sql));
        asSystem();
        assertEquals(0, query(listed).getRows().size());
        prepare("GRANT OWNERSHIP ON USER target TO ROLE r1 COPY CURRENT GRANTS");
        run(sql);
        asSystem();
        assertEquals("MONITOR", query(listed).getRows().get(0).getValue(1));
    }

    /** ACCOUNTADMIN sees every object, and is asked MODIFY for a comment where another role is asked OWNERSHIP. */
    @Test
    public void accountadminIsAskedModifyForAPolicysComment() {
        final String constraint = " AS () RETURNS JOIN_CONSTRAINT -> JOIN_CONSTRAINT(JOIN_REQUIRED => FALSE)";
        prepare("GRANT ROLE ACCOUNTADMIN TO USER u", "CREATE MASKING POLICY mp AS (v INT) RETURNS INT -> v",
            "CREATE ROW ACCESS POLICY rp AS (v INT) RETURNS BOOLEAN -> TRUE", "CREATE JOIN POLICY jp" + constraint);
        for (final String[] policy : new String[][] {{"MASKING POLICY", "MP"}, {"ROW ACCESS POLICY", "RP"},
            {"JOIN POLICY", "JP"}}) {
            final String sql = "COMMENT ON " + policy[0] + " " + policy[1] + " IS 'c'";
            prepare("GRANT OWNERSHIP ON " + policy[0] + " " + policy[1] + " TO ROLE r1");
            as("ACCOUNTADMIN");
            assertEquals("SQL access control error:\nInsufficient privileges to operate on "
                + policy[0].toLowerCase(Locale.ROOT).replace(' ', '_') + " '" + policy[1]
                + "'. Your primary role ACCOUNTADMIN must have MODIFY granted on POLICY D.S." + policy[1] + ".",
                refusal(sql), sql);
            assertEquals(refusal("ALTER " + policy[0] + " " + policy[1] + " SET COMMENT = 'c'"), refusal(sql), sql);
            as("R1");
            run(sql);
        }
    }
}
