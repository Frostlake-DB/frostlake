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
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.Transaction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A request sent to the sessions' engine from inside a request the same thread runs - a handler that reaches the
 * engine through a session of its own - ends no session as it returns: the thread holds the engine for the request
 * around it, and ending a session takes the engine alone. A session the inner request aborted ends once the request
 * around it is over, its transaction rolled back.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class RequestInsideARequestEndsNoSessionTest {

    private static final long JOIN_MILLIS = 60000L;

    private static volatile ConcurrentDatabaseEngine reachedThrough;
    private static volatile SessionContext innerSession;
    private static volatile long aborts;
    private static volatile String innerAnswer;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine sessions;
    private Thread outerRequest;

    /** What the outer statement calls: a request of another session, sent on the outer request's own thread. */
    public static int abortInside(final int value) {
        final StringBuilder out = new StringBuilder();
        try {
            for (final Row row : reachedThrough.executeQuery("SELECT SYSTEM$ABORT_SESSION(" + aborts + ")",
                    innerSession).getRows()) {
                out.append(row.getValue(0));
            }
        } catch (final RuntimeException refused) {
            out.append("REFUSED ").append(refused.getMessage());
        }
        innerAnswer = out.toString();
        return value;
    }

    @AfterEach
    public void tearDown() {
        // A request that never ended holds the engine: shutting it down would wait for it too.
        if (outerRequest != null && outerRequest.isAlive()) {
            return;
        }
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theSessionAnInnerRequestAbortedEndsOnceTheOuterRequestIsOver(final boolean parallelWrites)
            throws InterruptedException {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(config);
        sessions = ConcurrentDatabaseEngine.sharing(engine);
        final SessionContext aborted = sessions.createSession();
        perform(aborted, "CREATE DATABASE d");
        perform(aborted, "CREATE TABLE d.PUBLIC.t (k INT)");
        perform(aborted, "INSERT INTO d.PUBLIC.t VALUES (1)");
        perform(aborted, """
            CREATE FUNCTION d.PUBLIC.abort_inside(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) {
                return dev.frostlake.RequestInsideARequestEndsNoSessionTest.abortInside(x); } } $$""");
        // What ends the session rolls its transaction back and, the engine held alone, drops its temporary table.
        perform(aborted, "CREATE TEMPORARY TABLE d.PUBLIC.own (k INT)");
        perform(aborted, "BEGIN");
        perform(aborted, "INSERT INTO d.PUBLIC.t VALUES (2)");
        final long number = aborted.getSettings().getSessionNumber();
        final SessionContext outer = sessions.createSession();
        reachedThrough = sessions;
        innerSession = sessions.createSession();
        aborts = number;
        innerAnswer = null;

        final String[] outerAnswer = new String[1];
        outerRequest = new Thread(new Runnable() {
            @Override
            public void run() {
                outerAnswer[0] = say(outer, "SELECT d.PUBLIC.abort_inside(7)");
            }
        }, "outer request");
        outerRequest.setDaemon(true);
        outerRequest.start();
        outerRequest.join(JOIN_MILLIS);
        assertFalse(outerRequest.isAlive(), "the outer request never ended: its inner request, answered \""
            + innerAnswer + "\", waits for the engine its own thread holds");

        assertEquals("session [" + number + "] terminated.", innerAnswer);
        assertEquals("7", outerAnswer[0]);
        assertEquals("REFUSED " + SessionDirectory.SESSION_GONE, say(aborted, "SELECT 1"));
        assertNull(sessions.getSession(aborted.getSessionId()), "the aborted session has ended");
        for (final Transaction open : engine.getTransactionManager().getActiveTransactions()) {
            assertFalse(open.getSessionNumber() != null && open.getSessionNumber().longValue() == number,
                "the aborted session's transaction is rolled back");
        }
        assertFalse(engine.holdsTemporaryObjectsOf(number), "the aborted session's temporary table is dropped");
        assertEquals("1", say(sessions.createSession(), "SELECT k FROM d.PUBLIC.t ORDER BY k"));
    }
}
