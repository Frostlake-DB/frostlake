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
 * SHOW TRANSACTIONS and SHOW LOCKS list the current user's transactions and locks, in all of the user's sessions.
 * IN ACCOUNT reaches every user's for a session with the ACCOUNTADMIN role; "for all other roles" it lists what the
 * listing without it does (documented). Engine only: the live account allows no CREATE USER.
 */
public class TransactionListingsByUserTest {

    private DatabaseEngine engine;
    private String systemRole;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        systemRole = engine.getSessionContext().getCurrentRole();
        engine.execute("CREATE DATABASE tl");
        engine.execute("USE SCHEMA tl.public");
        engine.execute("CREATE TABLE held (id INT, v INT)");
        engine.execute("INSERT INTO held VALUES (1, 1)");
        engine.execute("CREATE ROLE tl_r");
        engine.execute("GRANT USAGE ON DATABASE tl TO ROLE tl_r");
        engine.execute("GRANT USAGE ON SCHEMA tl.public TO ROLE tl_r");
        engine.execute("GRANT SELECT, UPDATE ON TABLE held TO ROLE tl_r");
        engine.execute("CREATE USER tl_holder DEFAULT_SECONDARY_ROLES = ()");
        engine.execute("CREATE USER tl_other DEFAULT_SECONDARY_ROLES = ()");
        engine.execute("CREATE USER tl_admin DEFAULT_SECONDARY_ROLES = ()");
        engine.execute("GRANT ROLE tl_r TO USER tl_holder");
        engine.execute("GRANT ROLE tl_r TO USER tl_other");
        engine.execute("GRANT ROLE ACCOUNTADMIN TO USER tl_admin");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.setCurrentUser("SYSTEM");
            engine.setCurrentRole(systemRole);
            engine.shutdown();
        }
    }

    private void as(final String user, final String role) {
        engine.getSessionContext().clearActiveRoles();
        engine.setCurrentUser(user);
        engine.setCurrentRole(role);
    }

    /** The users SHOW TRANSACTIONS lists, one per transaction. */
    private String users(final String sql) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() > 0 ? "," : "").append(row.getValue(1));
        }
        return out.toString();
    }

    /** The resource, type and status of each lock a SHOW LOCKS lists. */
    private String locks(final String sql, final int resource) {
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            out.append(out.length() > 0 ? "," : "").append(row.getValue(resource)).append('|')
                .append(row.getValue(resource + 1)).append('|').append(row.getValue(resource + 4));
        }
        return out.toString();
    }

    @Test
    public void anotherUsersTransactionIsListedToTheAccountAdministratorAlone() {
        as("tl_holder", "tl_r");
        engine.execute("BEGIN");
        engine.execute("UPDATE held SET v = 2 WHERE id = 1");
        final String held = "TL.PUBLIC.HELD|PARTITIONS|HOLDING";
        assertEquals("TL_HOLDER", users("SHOW TRANSACTIONS"));
        assertEquals("TL_HOLDER", users("SHOW TRANSACTIONS IN ACCOUNT"));
        assertEquals(held, locks("SHOW LOCKS", 0));
        assertEquals(held, locks("SHOW LOCKS IN ACCOUNT", 1));

        as("tl_other", "tl_r");
        assertEquals("", users("SHOW TRANSACTIONS"));
        assertEquals("", users("SHOW TRANSACTIONS IN ACCOUNT"));
        assertEquals("", locks("SHOW LOCKS", 0));
        assertEquals("", locks("SHOW LOCKS IN ACCOUNT", 1));

        as("tl_admin", "ACCOUNTADMIN");
        assertEquals("", users("SHOW TRANSACTIONS"));
        assertEquals("TL_HOLDER", users("SHOW TRANSACTIONS IN ACCOUNT"));
        assertEquals("", locks("SHOW LOCKS", 0));
        assertEquals(held, locks("SHOW LOCKS IN ACCOUNT", 1));

        as("tl_holder", "tl_r");
        engine.execute("ROLLBACK");
        assertEquals("", users("SHOW TRANSACTIONS IN ACCOUNT"));
    }
}
