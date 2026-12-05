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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A SHOW lists the objects the rights of the statement reach, or every object for rights that hold MANAGE GRANTS.
 * The rights are worked out once for all the objects one SHOW lists and afresh for every statement, so a grant made
 * between two SHOWs shows in the second. Engine only: the live account allows no CREATE ROLE, CREATE USER or GRANT.
 */
public class ShowListingRightsTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.setCurrentRole("SYSADMIN");
        engine.execute("CREATE DATABASE sl");
        engine.execute("CREATE SCHEMA sl.s");
        engine.execute("CREATE TABLE sl.s.granted (a INT)");
        engine.execute("CREATE TABLE sl.s.ungranted (a INT)");
        engine.execute("CREATE PROCEDURE sl.s.p_granted(x INT) RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN x; END $$");
        engine.execute("CREATE PROCEDURE sl.s.p_ungranted() RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN 1; END $$");
        engine.execute("CREATE ROLE sl_r");
        engine.execute("CREATE ROLE sl_grants");
        engine.execute("CREATE USER sl_u");
        engine.execute("GRANT ROLE sl_r TO USER sl_u");
        engine.execute("GRANT ROLE sl_grants TO USER sl_u");
        engine.execute("GRANT USAGE ON DATABASE sl TO ROLE sl_r");
        engine.execute("GRANT USAGE ON SCHEMA sl.s TO ROLE sl_r");
        engine.execute("GRANT SELECT ON TABLE sl.s.granted TO ROLE sl_r");
        engine.execute("GRANT USAGE ON PROCEDURE sl.s.p_granted(INT) TO ROLE sl_r");
        engine.setCurrentRole("ACCOUNTADMIN");
        engine.execute("GRANT MANAGE GRANTS ON ACCOUNT TO ROLE sl_grants");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    /** One column of a SHOW's rows, joined by " ; " in the order listed. */
    private String names(final String sql, final int column) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() > 0 ? " ; " : "").append(row.getValue(column));
        }
        return out.toString();
    }

    private void as(final String role) {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser("SL_U");
        engine.execute("USE ROLE " + role);
        engine.execute("USE SECONDARY ROLES NONE");
    }

    private void asSysadmin() {
        engine.setCurrentUser("SYSTEM");
        engine.execute("USE ROLE SYSADMIN");
    }

    @Test
    public void aShowListsWhatTheRolesReach() {
        as("sl_r");
        assertEquals("GRANTED", names("SHOW TABLES IN SCHEMA sl.s", 1));
        assertEquals("P_GRANTED", names("SHOW PROCEDURES LIKE 'P%' IN SCHEMA sl.s", 1));
    }

    @Test
    public void rightsHoldingManageGrantsSeeEveryObject() {
        as("sl_grants");
        assertEquals("GRANTED ; UNGRANTED", names("SHOW TABLES IN SCHEMA sl.s", 1));
        assertEquals("P_GRANTED ; P_UNGRANTED", names("SHOW PROCEDURES LIKE 'P%' IN SCHEMA sl.s", 1));
    }

    @Test
    public void aGrantMadeBetweenTwoShowsShowsInTheSecond() {
        as("sl_r");
        assertEquals("GRANTED", names("SHOW TABLES IN SCHEMA sl.s", 1));
        asSysadmin();
        engine.execute("GRANT SELECT ON TABLE sl.s.ungranted TO ROLE sl_r");
        engine.execute("GRANT USAGE ON PROCEDURE sl.s.p_ungranted() TO ROLE sl_r");
        as("sl_r");
        assertEquals("GRANTED ; UNGRANTED", names("SHOW TABLES IN SCHEMA sl.s", 1));
        assertEquals("P_GRANTED ; P_UNGRANTED", names("SHOW PROCEDURES LIKE 'P%' IN SCHEMA sl.s", 1));
        asSysadmin();
        engine.execute("REVOKE USAGE ON SCHEMA sl.s FROM ROLE sl_r");
        as("sl_r");
        assertEquals("", names("SHOW TABLES IN SCHEMA sl.s", 1));
    }
}
