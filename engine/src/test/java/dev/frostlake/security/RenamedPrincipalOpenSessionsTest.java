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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A role or a user renamed while other sessions act with it: each open session goes on acting with the role, and as
 * the user, under the new name, and a role or user that takes the old name later is none of theirs. Engine only: the
 * live account allows no CREATE ROLE or CREATE USER.
 */
public class RenamedPrincipalOpenSessionsTest {

    private static final String PASSWORD = "Right-Passw0rd-123";

    private ConcurrentDatabaseEngine engine;
    private SessionContext admin;

    @BeforeEach
    public void startEngine() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        engine = new ConcurrentDatabaseEngine(config);
        admin = engine.createSession();
        for (final String sql : new String[] {
            "CREATE DATABASE rp", "CREATE TABLE rp.public.t (a INT)", "INSERT INTO rp.public.t VALUES (1)",
            "CREATE ROLE rp_reader", "CREATE ROLE rp_extra",
            "GRANT USAGE ON DATABASE rp TO ROLE rp_reader", "GRANT USAGE ON SCHEMA rp.public TO ROLE rp_reader",
            "GRANT SELECT ON TABLE rp.public.t TO ROLE rp_reader",
            "CREATE USER rp_ann PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = rp_reader DEFAULT_SECONDARY_ROLES = ()",
            "GRANT ROLE rp_reader TO USER rp_ann", "GRANT ROLE rp_extra TO USER rp_ann",
        }) {
            assertFalse(say(admin, sql).startsWith("REFUSED"), sql);
        }
    }

    @AfterEach
    public void stopEngine() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private SessionContext signIn(final String user) {
        final SessionContext session = engine.createSession();
        assertTrue(engine.signIn(session, user, PASSWORD), user);
        return session;
    }

    /** A statement's answer: its rows as "a|b ;; c|d", or "REFUSED " and the refusal. */
    private String say(final SessionContext session, final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : engine.executeQuery(sql, session).getRows()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < row.getValues().size(); i++) {
                    out.append(i == 0 ? "" : "|").append(row.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    @Test
    public void anOpenSessionGoesOnActingWithARenamedRole() {
        final SessionContext ann = signIn("RP_ANN");
        assertEquals("RP_ANN|RP_READER|1", say(ann, "SELECT CURRENT_USER(), CURRENT_ROLE(), a FROM rp.public.t"));
        assertEquals("", say(ann, "USE SECONDARY ROLES rp_extra").replace("Statement executed successfully.", ""));
        say(admin, "ALTER ROLE rp_reader RENAME TO rp_reader2");
        say(admin, "ALTER ROLE rp_extra RENAME TO rp_extra2");
        assertEquals("RP_ANN|RP_READER2|1", say(ann, "SELECT CURRENT_USER(), CURRENT_ROLE(), a FROM rp.public.t"));
        assertEquals("{\"roles\":\"RP_EXTRA2\",\"value\":\"RP_EXTRA2\"}", say(ann, "SELECT CURRENT_SECONDARY_ROLES()"));
        // A role that takes the old name is another role: the session does not act with it.
        say(admin, "CREATE ROLE rp_reader");
        assertEquals("RP_READER2", say(ann, "SELECT CURRENT_ROLE()"));
        // A session that opens now starts from the names as they are.
        say(admin, "GRANT ROLE rp_reader TO USER rp_ann");
        final SessionContext later = signIn("RP_ANN");
        assertEquals("RP_READER", say(later, "SELECT CURRENT_ROLE()"));
        assertEquals("RP_READER2|1", say(ann, "SELECT CURRENT_ROLE(), a FROM rp.public.t"));
    }

    @Test
    public void anOpenSessionGoesOnRunningAsARenamedUser() {
        final SessionContext ann = signIn("RP_ANN");
        assertEquals("RP_ANN|1", say(ann, "SELECT CURRENT_USER(), a FROM rp.public.t"));
        say(admin, "ALTER USER rp_ann RENAME TO rp_anna");
        assertEquals("RP_ANNA|RP_READER|1", say(ann, "SELECT CURRENT_USER(), CURRENT_ROLE(), a FROM rp.public.t"));
        // The roles granted to the user are the renamed user's: the session may still switch among them.
        assertFalse(say(ann, "USE ROLE rp_extra").startsWith("REFUSED"));
        assertEquals("RP_ANNA|RP_EXTRA", say(ann, "SELECT CURRENT_USER(), CURRENT_ROLE()"));
        // A user that takes the old name is another user.
        say(admin, "CREATE USER rp_ann PASSWORD = '" + PASSWORD + "'");
        assertEquals("RP_ANNA", say(ann, "SELECT CURRENT_USER()"));
        assertEquals("RP_ANN", say(signIn("RP_ANN"), "SELECT CURRENT_USER()"));
    }

    /** The user column of the one transaction SHOW TRANSACTIONS IN ACCOUNT lists. */
    private String transactionUser() {
        final ResultSet listed = engine.executeQuery("SHOW TRANSACTIONS IN ACCOUNT", admin);
        assertEquals(1, listed.getRows().size());
        for (int i = 0; i < listed.getColumns().size(); i++) {
            if ("user".equalsIgnoreCase(listed.getColumns().get(i).getName())) {
                return String.valueOf(listed.getRows().get(0).getValue(i));
            }
        }
        throw new AssertionError("SHOW TRANSACTIONS has no user column");
    }

    @Test
    public void anOpenTransactionIsListedUnderItsUsersNewName() {
        final SessionContext ann = signIn("RP_ANN");
        say(ann, "BEGIN");
        assertEquals("RP_ANN", transactionUser());
        say(admin, "ALTER USER rp_ann RENAME TO rp_anna");
        assertEquals("RP_ANNA", transactionUser());
        // A user that takes the old name is another user: the open transaction is not its own.
        say(admin, "CREATE USER rp_ann PASSWORD = '" + PASSWORD + "'");
        assertEquals("RP_ANNA", transactionUser());
        say(ann, "ROLLBACK");
    }

    @Test
    public void theSessionThatRenamesItsOwnRoleGoesOnActingWithIt() {
        say(admin, "CREATE ROLE rp_own");
        say(admin, "GRANT ROLE rp_own TO ROLE ACCOUNTADMIN");
        final String before = say(admin, "SELECT CURRENT_ROLE()");
        say(admin, "USE ROLE rp_own");
        say(admin, "USE ROLE " + before);
        say(admin, "USE SECONDARY ROLES rp_own");
        say(admin, "ALTER ROLE rp_own RENAME TO rp_own2");
        assertEquals("{\"roles\":\"RP_OWN2\",\"value\":\"RP_OWN2\"}",
            say(admin, "SELECT CURRENT_SECONDARY_ROLES()"));
        // The role that takes the old name is not put in use by the rename the session already followed.
        say(admin, "CREATE ROLE rp_own");
        assertEquals("{\"roles\":\"RP_OWN2\",\"value\":\"RP_OWN2\"}",
            say(admin, "SELECT CURRENT_SECONDARY_ROLES()"));
    }

    /**
     * DEFAULT_ROLE is the name of a role, as DEFAULT_WAREHOUSE is a warehouse's: a rename of the role does not follow
     * it there, and a login finds no role of that name. The engine's own answer; the account's is not known.
     */
    @Test
    public void aUsersDefaultRoleKeepsTheNameItWasGiven() {
        final String shown = "SELECT \"value\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) "
            + "WHERE \"property\" = 'DEFAULT_ROLE'";
        say(admin, "ALTER ROLE rp_reader RENAME TO rp_reader2");
        say(admin, "DESCRIBE USER rp_ann");
        assertEquals("RP_READER", say(admin, shown));
        assertEquals("PUBLIC", say(signIn("RP_ANN"), "SELECT CURRENT_ROLE()"));
        say(admin, "ALTER USER rp_ann SET DEFAULT_ROLE = rp_reader2");
        assertEquals("RP_READER2", say(signIn("RP_ANN"), "SELECT CURRENT_ROLE()"));
    }
}
