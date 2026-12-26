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
import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a signed-in user may do to another user's sessions, transactions and statements. Alice works on warehouse WA
 * and Bob on WB; Bob holds nothing else, Olga's role holds OPERATE on WA, Mona's MONITOR, Oscar's owns the user
 * Alice, and Ann is an administrator of the account. Engine only: it signs users in to the embedded engine's sessions.
 */
public class OtherUsersSessionsTest {

    private static final String PASSWORD = "Right-Passw0rd-123";
    private static final String NOT_EXECUTING = "Identified SQL statement is not currently executing.";
    private static final long LONG_WAIT_MILLIS = 60000L;

    /** A block that runs until something ends it. */
    private static final String ENDLESS = """
        EXECUTE IMMEDIATE $$
        DECLARE
          i INT DEFAULT 0;
        BEGIN
          WHILE (TRUE) DO
            i := i + 1;
          END WHILE;
          RETURN i;
        END;
        $$""";

    private ConcurrentDatabaseEngine engine;
    private SessionContext alice;

    @BeforeEach
    public void startEngine() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        engine = new ConcurrentDatabaseEngine(config);
        final SessionContext setup = engine.createSession();
        for (final String sql : new String[] {
            "CREATE WAREHOUSE wa", "CREATE WAREHOUSE wb", "CREATE DATABASE d",
            "CREATE ROLE worker", "CREATE ROLE operator", "CREATE ROLE watcher", "CREATE ROLE keeper",
            "GRANT USAGE ON WAREHOUSE wa TO ROLE worker", "GRANT ALL ON DATABASE d TO ROLE worker",
            "GRANT ALL ON SCHEMA d.public TO ROLE worker", "GRANT USAGE ON WAREHOUSE wb TO ROLE PUBLIC",
            "GRANT OPERATE ON WAREHOUSE wa TO ROLE operator", "GRANT MONITOR ON WAREHOUSE wa TO ROLE watcher",
            user("alice", "worker", "wa"), user("bob", "PUBLIC", "wb"), user("olga", "operator", "wb"),
            user("mona", "watcher", "wb"), user("oscar", "keeper", "wb"), user("ann", "ACCOUNTADMIN", "wb"),
            "GRANT ROLE worker TO USER alice", "GRANT ROLE operator TO USER olga", "GRANT ROLE watcher TO USER mona",
            "GRANT ROLE keeper TO USER oscar", "GRANT ROLE ACCOUNTADMIN TO USER ann",
            "GRANT OWNERSHIP ON USER alice TO ROLE keeper",
        }) {
            assertFalse(say(setup, sql).startsWith("REFUSED"), sql);
        }
        alice = signIn("ALICE");
        assertEquals("ALICE|WORKER|WA", say(alice, "SELECT CURRENT_USER(), CURRENT_ROLE(), CURRENT_WAREHOUSE()"));
    }

    @AfterEach
    public void stopEngine() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private static String user(final String name, final String role, final String warehouse) {
        return "CREATE USER " + name + " PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = " + role
            + " DEFAULT_WAREHOUSE = " + warehouse + " DEFAULT_SECONDARY_ROLES = ()";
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

    private String numberOf(final SessionContext session) {
        return String.valueOf(session.getSettings().getSessionNumber());
    }

    @Test
    public void aSessionIsEndedByItsOwnUserTheUsersOwnerOrAnAdministrator() {
        final String abort = "SELECT SYSTEM$ABORT_SESSION(" + numberOf(alice) + ")";
        for (final String[] other : new String[][] {{"BOB", "PUBLIC"}, {"OLGA", "OPERATOR"}}) {
            assertEquals("REFUSED SQL access control error:\nInsufficient privileges to operate on user 'ALICE'. Your"
                + " primary role " + other[1] + " must have OWNERSHIP granted on USER ALICE.",
                say(signIn(other[0]), abort));
            assertEquals("1", say(alice, "SELECT 1"));
        }
        for (final String who : new String[] {"ALICE", "OSCAR", "ANN"}) {
            final SessionContext ended = signIn("ALICE");
            say(ended, "SELECT 1");
            assertEquals("session [" + numberOf(ended) + "] terminated.",
                say(signIn(who), "SELECT SYSTEM$ABORT_SESSION(" + numberOf(ended) + ")"), who);
            assertEquals(null, engine.getSession(ended.getSessionId()), who);
        }
    }

    @Test
    public void aTransactionIsEndedByItsOwnUserOrAnAdministrator() {
        say(alice, "CREATE TABLE d.public.t (n INT)");
        for (final String who : new String[] {"ALICE", "ANN"}) {
            say(alice, "BEGIN");
            say(alice, "INSERT INTO d.public.t VALUES (1)");
            final String id = say(alice, "SELECT CURRENT_TRANSACTION()");
            final String abort = "SELECT SYSTEM$ABORT_TRANSACTION(" + id + ")";
            for (final String other : new String[] {"BOB", "OLGA", "OSCAR"}) {
                assertEquals("Could not abort txn: " + id, say(signIn(other), abort), other);
            }
            assertEquals("1", say(alice, "SELECT COUNT(*) FROM d.public.t"));
            assertEquals("Aborted transaction id: " + id, say(signIn(who), abort), who);
            say(alice, "ROLLBACK");
            assertEquals("0", say(alice, "SELECT COUNT(*) FROM d.public.t"));
        }
    }

    /** The query ID of the statement a session runs, looked at for up to thirty seconds. */
    private String runningIn(final SessionContext session) throws InterruptedException {
        for (int attempt = 0; attempt < 3000; attempt++) {
            for (final QueryHistory running : engine.getEngine().getExecutor().getQueryHistoryTracker().getRunning()) {
                if (numberOf(session).equals(String.valueOf(running.getSessionId()))) {
                    return running.getQueryId();
                }
            }
            Thread.sleep(10L);
        }
        return null;
    }

    private Thread start(final SessionContext session, final String sql, final String[] answer) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                answer[0] = say(session, sql);
            }
        }, "second-user");
        thread.start();
        return thread;
    }

    @Test
    public void aRunningStatementIsCanceledByWhoMayOperateItsWarehouse() throws InterruptedException {
        say(alice, "ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 60");
        for (final String who : new String[] {"ALICE", "OLGA", "OSCAR", "ANN"}) {
            // Signing in waits for the engine too, so both have before the block takes it.
            final SessionContext bobs = signIn("BOB");
            final SessionContext other = signIn(who);
            final String[] block = new String[1];
            final Thread running = start(alice, ENDLESS, block);
            final String id = runningIn(alice);
            assertNotNull(id, who);
            final String cancel = "SELECT SYSTEM$CANCEL_QUERY('" + id + "')";
            final String[] refused = new String[1];
            final Thread bob = start(bobs, cancel, refused);
            // The call has read what it may cancel once it waits for the engine the block holds - or once it is
            // answered, where the block keeps the engine from nobody: statements that run beside each other.
            for (int attempt = 0; attempt < 3000 && bob.isAlive() && bob.getState() != Thread.State.WAITING
                    && bob.getState() != Thread.State.TIMED_WAITING; attempt++) {
                Thread.sleep(10L);
            }
            assertTrue(running.isAlive(), "the block goes on");
            assertEquals("query [" + id + "] terminated.", say(other, cancel), who);
            running.join(LONG_WAIT_MILLIS);
            bob.join(LONG_WAIT_MILLIS);
            assertTrue(block[0].contains("SQL execution canceled"), block[0]);
            assertEquals(NOT_EXECUTING, refused[0]);
        }
    }

    @Test
    public void theQueryHistoryListsAnotherUsersStatementsToWhoMayWatchTheirWarehouse() {
        final String secret = "SELECT 'alice-secret'";
        say(alice, secret);
        final SessionContext bob = signIn("BOB");
        say(bob, "SELECT 'bobs-own'");
        final String listed = "SELECT query_text, user_name, warehouse_name FROM TABLE(d.information_schema.%s) WHERE"
            + " query_text IN ('SELECT ''alice-secret''', 'SELECT ''bobs-own''') ORDER BY user_name";
        final String alices = secret + "|ALICE|WA";
        final String bobs = "SELECT 'bobs-own'|BOB|WB";
        say(engine.createSession(), "GRANT USAGE ON DATABASE d TO ROLE PUBLIC");
        for (final String[] seen : new String[][] {
            {"ALICE", alices}, {"BOB", bobs}, {"OLGA", alices}, {"MONA", alices}, {"OSCAR", ""},
            {"ANN", alices + " ;; " + bobs},
        }) {
            assertEquals(seen[1], say(signIn(seen[0]), String.format(listed, "query_history()")), seen[0]);
        }
        assertEquals("", say(bob, String.format(listed, "query_history_by_user(user_name => 'ALICE')")));
        assertEquals("", say(bob, String.format(listed, "query_history_by_warehouse(warehouse_name => 'WA')")));
        // What is not shown takes no place in the limit.
        say(bob, "SELECT 'bobs-own'");
        say(alice, secret);
        assertEquals(bobs, say(bob, String.format(listed, "query_history(result_limit => 2)")));

        final SessionContext ann = signIn("ANN");
        final String twice = bobs + " ;; " + bobs;
        assertEquals(twice, say(ann, String.format(listed, "query_history_by_user(user_name => 'BOB')")));
        assertEquals(twice, say(ann, String.format(listed, "query_history_by_warehouse(warehouse_name => 'WB')")));
        assertEquals(alices + " ;; " + alices, say(ann, String.format(listed,
            "query_history_by_warehouse(warehouse_name => 'WA')")));
    }
}
