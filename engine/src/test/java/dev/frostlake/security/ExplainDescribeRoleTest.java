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
import org.junit.jupiter.api.Test;

/**
 * EXPLAIN DESCRIBE ROLE (live-verified): the account's administrator is given the bare plan of a role that is there,
 * where the DESCRIBE itself is an unsupported feature; a role that is not there and a name of more than one part are
 * refused as the DESCRIBE refuses them; and a session acting as no administrator is refused for want of MONITOR ROLE,
 * EXPLAIN or not. Each test puts the session back on the role it ran with, all secondary roles in force.
 */
public class ExplainDescribeRoleTest extends MeasuredCellsTestSupport {

    private static final String BARE_PLAN = "GlobalStats: |     partitionsTotal=0 |     partitionsAssigned=0 |     "
        + "bytesAssigned=0 | Operations: | 1:0     ->Result   | ";

    /** The role the session ran with before the test moved it, or null when it did not. */
    private String formerRole;

    /** Puts the session back on the role it ran with, all secondary roles in force. */
    @AfterEach
    public void restoreRole() {
        if (formerRole != null) {
            engine.execute("USE ROLE " + formerRole);
            engine.execute("USE SECONDARY ROLES ALL");
            formerRole = null;
        }
    }

    /** Moves the session to a role, with no secondary role in force, remembering the role it ran with. */
    private void useRoleAlone(final String role) {
        if (formerRole == null) {
            formerRole = answer("SELECT CURRENT_ROLE()");
        }
        engine.execute("USE ROLE " + role);
        engine.execute("USE SECONDARY ROLES NONE");
    }

    @Test
    public void theAdministratorIsGivenAPlan() {
        actAsAccountAdministrator();
        useRoleAlone("ACCOUNTADMIN");
        assertCells(new String[][] {
            {"EXPLAIN USING TEXT DESCRIBE ROLE PUBLIC", BARE_PLAN},
            {"EXPLAIN USING TEXT DESC ROLE ACCOUNTADMIN", BARE_PLAN},
            {"EXPLAIN USING TEXT DESCRIBE ROLE SYSADMIN", BARE_PLAN},
            {"EXPLAIN USING TEXT DESCRIBE ROLE IDENTIFIER('PUBLIC')", BARE_PLAN},
            {"EXPLAIN USING JSON DESCRIBE ROLE PUBLIC", "{\"GlobalStats\":{\"partitionsTotal\":0,"
                + "\"partitionsAssigned\":0,\"bytesAssigned\":0},\"Operations\":[[{\"id\":0,\"operation\":\"Result\"}]]}"},
            {"DESCRIBE ROLE PUBLIC", "REFUSED Unsupported feature 'ROLE'."},
            {"EXPLAIN DESCRIBE ROLE nosuchrole_x", "REFUSED SQL compilation error: | Role 'NOSUCHROLE_X' does not exist "
                + "or not authorized. Your primary role <ROLE> must have at least one privilege granted on ROLE "
                + "NOSUCHROLE_X."},
            {"EXPLAIN DESCRIBE ROLE \"public\"", "REFUSED SQL compilation error: | Role '\"public\"' does not exist or "
                + "not authorized. Your primary role <ROLE> must have at least one privilege granted on ROLE "
                + "\"public\"."},
            {"EXPLAIN DESCRIBE ROLE a.b", "REFUSED SQL compilation error: | Object does not exist, or operation cannot "
                + "be performed."},
        });
    }

    @Test
    public void anotherRoleIsRefusedAsTheDescribeIs() {
        actAsAccountAdministrator();
        useRoleAlone("SYSADMIN");
        for (final String role : new String[] {"PUBLIC", "ACCOUNTADMIN", "SYSADMIN"}) {
            assertAnswer("REFUSED SQL access control error: | Insufficient privileges to operate on role '" + role
                + "'. Your primary role <ROLE> must have MONITOR ROLE granted on ACCOUNT <ACCOUNT>.",
                "EXPLAIN DESCRIBE ROLE " + role);
        }
    }
}
