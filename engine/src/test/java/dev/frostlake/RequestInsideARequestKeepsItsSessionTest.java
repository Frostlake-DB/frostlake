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

package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request sent to the sessions' engine from inside a request the same thread runs - a handler that reaches the
 * engine through another session - runs in that other session and leaves the thread to the request around it as it
 * found it: the outer request goes on in its own session, with its current database and schema and in its open
 * transaction, and its session keeps both once the request is over.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class RequestInsideARequestKeepsItsSessionTest {

    private static volatile ConcurrentDatabaseEngine reachedThrough;
    private static volatile SessionContext innerSession;
    private static volatile String innerAnswer;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine sessions;
    private SessionContext outer;

    /** What the outer statement calls: a request of another session, sent on the outer request's own thread. */
    public static int askInside(final int value) {
        final StringBuilder out = new StringBuilder();
        try {
            for (final Row row : reachedThrough.executeQuery(
                    "SELECT CURRENT_SCHEMA(), (SELECT COUNT(*) FROM d.own.t), CURRENT_TRANSACTION() IS NULL",
                    innerSession).getRows()) {
                out.append(row.getValue(0)).append('|').append(row.getValue(1)).append('|').append(row.getValue(2));
            }
        } catch (final RuntimeException refused) {
            out.append("REFUSED ").append(refused.getMessage());
        }
        innerAnswer = out.toString();
        return value;
    }

    @AfterEach
    public void tearDown() {
        if (sessions != null) {
            sessions.shutdown();
        }
        if (engine != null) {
            engine.shutdown();
        }
    }

    private String say(final SessionContext in, final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : sessions.executeQuery(sql, in).getRows()) {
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

    private void perform(final SessionContext in, final String sql) {
        final String answered = say(in, sql);
        assertFalse(answered.startsWith("REFUSED"), sql + " => " + answered);
    }

    /** An outer session standing in {@code d.own} with a row of its open transaction, and an inner one elsewhere. */
    private void start(final boolean parallelWrites) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(config);
        sessions = ConcurrentDatabaseEngine.sharing(engine);
        outer = sessions.createSession();
        perform(outer, "CREATE DATABASE d");
        perform(outer, "CREATE SCHEMA d.own");
        perform(outer, "CREATE TABLE d.own.t (k INT)");
        perform(outer, """
            CREATE FUNCTION d.PUBLIC.ask_inside(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) {
                return dev.frostlake.RequestInsideARequestKeepsItsSessionTest.askInside(x); } } $$""");
        perform(outer, "USE SCHEMA d.own");
        perform(outer, "BEGIN");
        perform(outer, "INSERT INTO t VALUES (1)");
        innerSession = sessions.createSession();
        perform(innerSession, "USE SCHEMA d.PUBLIC");
        reachedThrough = sessions;
        innerAnswer = null;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theOuterSessionKeepsItsPlaceAndItsTransactionPastAQueryThatSendsARequest(final boolean parallelWrites) {
        start(parallelWrites);
        final Long transaction = outer.getTransactionId();

        assertEquals("7", say(outer, "SELECT d.PUBLIC.ask_inside(7)"));

        assertEquals("PUBLIC|0|true", innerAnswer,
            "the inner request ran in its own session, outside the outer one's transaction");
        assertEquals(transaction, outer.getTransactionId(), "the outer session's transaction is still its own");
        assertEquals("D|OWN|1", say(outer, "SELECT CURRENT_DATABASE(), CURRENT_SCHEMA(), COUNT(*) FROM t"));
        assertEquals("PUBLIC", say(innerSession, "SELECT CURRENT_SCHEMA()"));
        perform(outer, "ROLLBACK");
        assertEquals("0", say(innerSession, "SELECT COUNT(*) FROM d.own.t"));
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "no transaction is left open");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementThatSendsARequestWritesInItsOwnTransaction(final boolean parallelWrites) {
        start(parallelWrites);
        final Long transaction = outer.getTransactionId();

        perform(outer, "INSERT INTO t SELECT d.PUBLIC.ask_inside(2)");

        assertEquals("PUBLIC|0|true", innerAnswer);
        assertEquals(transaction, outer.getTransactionId(), "the outer session's transaction is still its own");
        assertEquals("OWN|1 ;; OWN|2", say(outer, "SELECT CURRENT_SCHEMA(), k FROM t ORDER BY k"));
        assertEquals("0", say(innerSession, "SELECT COUNT(*) FROM d.own.t"),
            "what the statement wrote waits for the outer session's COMMIT");
        perform(outer, "ROLLBACK");
        assertEquals("0", say(innerSession, "SELECT COUNT(*) FROM d.own.t"));
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "no transaction is left open");
    }
}
