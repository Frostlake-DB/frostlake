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
package dev.frostlake.http;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.Transaction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A session's end and its requests: a request that reaches its turn after the session was released, logged out or
 * expired is refused as the request of a session that no longer exists and leaves nothing behind, a request that came
 * first is waited for and what it left is taken back, and a session whose request runs or waits to run is not idle,
 * however long the request takes. Each case runs with sessions writing one at a time and beside each other.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SessionEndBesideRequestTest {

    private static final String REFUSED_GONE = "REFUSED " + SessionDirectory.SESSION_GONE;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private long number;

    /** What a held statement calls: it stays here until the test lets it go on. */
    public static int hold(final int value) {
        reached.countDown();
        boolean interrupted = false;
        while (true) {
            try {
                BoundedWait.await(release);
                break;
            } catch (final InterruptedException stopped) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    private void start(final boolean parallelWrites) {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new ConcurrentDatabaseEngine(config);
        final SessionContext setup = engine.createSession();
        perform(setup, "CREATE DATABASE d");
        perform(setup, "CREATE TABLE d.PUBLIC.t (k INT)");
        perform(setup, "INSERT INTO d.PUBLIC.t VALUES (1)");
        perform(setup, """
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.http.SessionEndBesideRequestTest.hold(x); } } $$""");
        engine.endSession(setup);
        session = engine.createSession();
        perform(session, "USE SCHEMA d.PUBLIC");
        number = session.getSettings().getSessionNumber();
    }

    @AfterEach
    public void tearDown() {
        if (release != null) {
            release.countDown();
        }
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** A statement's answer on one line: rows as "a|b ;; c|d", or "REFUSED " and the refusal. */
    private String say(final SessionContext in, final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : engine.executeQuery(sql, in).getRows()) {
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

    private Thread inBackground(final String name, final String[] answer, final SessionContext in, final String sql) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                answer[0] = say(in, sql);
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Waits until a thread stands before a monitor another thread holds; fails where it ends or never gets there. */
    private static void awaitBlocked(final Thread thread) throws InterruptedException {
        for (int attempt = 0; attempt < 30000; attempt++) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.BLOCKED) {
                return;
            }
            if (state == Thread.State.TERMINATED) {
                fail("The thread \"" + thread.getName() + "\" ended where it should wait for the session");
            }
            Thread.sleep(2L);
        }
        fail("The thread \"" + thread.getName() + "\" never came to wait for the session");
    }

    /** How many transactions stand open under the session's number. */
    private int openTransactions() {
        int open = 0;
        for (final Transaction transaction : engine.getEngine().getTransactionManager().getActiveTransactions()) {
            if (transaction.getSessionNumber() != null && transaction.getSessionNumber().longValue() == number) {
                open++;
            }
        }
        return open;
    }

    /** Nothing of the ended session is left: no transaction, no temporary object, no entry anywhere. */
    private void assertNothingLeft() {
        assertEquals(0, openTransactions(), "no transaction stays open under the ended session");
        assertFalse(engine.getEngine().holdsTemporaryObjectsOf(number), "no temporary object stays");
        assertNull(engine.getEngine().getSessionDirectory().find(number), "the session is no longer abortable");
        assertNull(engine.getSession(session.getSessionId()), "the server holds no session under the id");
        final SessionContext reader = engine.createSession();
        assertEquals("1", say(reader, "SELECT k FROM d.PUBLIC.t ORDER BY k"));
        perform(reader, "ALTER SESSION SET LOCK_TIMEOUT = 1");
        assertEquals("1|0", say(reader, "UPDATE d.PUBLIC.t SET k = 1 WHERE k = 1"), "the table is held by nobody");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRequestOfAReleasedSessionIsRefusedAndLeavesNothing(final boolean parallelWrites) {
        start(parallelWrites);
        engine.endSession(session);
        assertEquals(REFUSED_GONE, say(session, "BEGIN; INSERT INTO t VALUES (9)"));
        assertEquals(REFUSED_GONE, say(session, "CREATE TEMPORARY TABLE kept (a INT)"));
        assertEquals(REFUSED_GONE, say(session, "SELECT 1"));
        try {
            engine.shapeOf("SELECT 1", session);
            fail("a describe in an ended session is refused");
        } catch (final RuntimeException refused) {
            assertEquals(SessionDirectory.SESSION_GONE, refused.getMessage());
        }
        assertNothingLeft();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRequestOfAnExpiredSessionIsRefusedAndLeavesNothing(final boolean parallelWrites) {
        start(parallelWrites);
        perform(session, "CREATE TEMPORARY TABLE kept (a INT)");
        perform(session, "BEGIN");
        perform(session, "INSERT INTO t VALUES (7)");
        assertEquals(1, engine.expireIdleSessions(-1L));
        assertEquals(REFUSED_GONE, say(session, "COMMIT"));
        assertEquals(REFUSED_GONE, say(session, "BEGIN; INSERT INTO t VALUES (9)"));
        assertNothingLeft();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRequestWaitingAsItsSessionEndsRunsFirstOrIsRefusedAndLeavesNothing(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final String[] first = new String[1];
        final Thread running = inBackground("running request", first, session, "SELECT hold(1)");
        BoundedWait.await(reached);
        final String[] second = new String[1];
        final Thread waiting = inBackground("waiting request", second, session,
            "CREATE TEMPORARY TABLE kept (a INT); BEGIN; INSERT INTO t VALUES (9)");
        final Thread ending = new Thread(new Runnable() {
            @Override
            public void run() {
                engine.endSession(session);
            }
        }, "session end");
        ending.setDaemon(true);
        ending.start();
        awaitBlocked(waiting);
        awaitBlocked(ending);
        release.countDown();
        BoundedWait.join(running);
        BoundedWait.join(waiting);
        BoundedWait.join(ending);
        assertEquals("1", first[0], "the request that ran is answered");
        // Whichever of the two gets the session next: the request runs and the end takes back what it began, or the
        // end comes first and the request is refused.
        assertTrue(REFUSED_GONE.equals(second[0]) || !second[0].startsWith("REFUSED"), second[0]);
        assertEquals(REFUSED_GONE, say(session, "SELECT 1"));
        assertNothingLeft();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theIdleSweepLeavesASessionWhoseRequestRunsOrWaits(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final SessionContext idle = engine.createSession();
        perform(session, "BEGIN");
        perform(session, "INSERT INTO t VALUES (5)");
        final String[] first = new String[1];
        final Thread running = inBackground("running request", first, session, "SELECT hold(1)");
        BoundedWait.await(reached);
        final String[] second = new String[1];
        final Thread waiting = inBackground("waiting request", second, session, "INSERT INTO t VALUES (6)");
        awaitBlocked(waiting);
        final long whileRunning = System.currentTimeMillis();
        final int[] ended = new int[1];
        final Thread sweep = new Thread(new Runnable() {
            @Override
            public void run() {
                ended[0] = engine.expireIdleSessions(-1L);
            }
        }, "idle sweep");
        sweep.setDaemon(true);
        sweep.start();
        // The sweep ends while the request is still held: it waits for no session's request.
        BoundedWait.join(sweep);
        assertEquals(1, ended[0], "only the session with no request idled out");
        assertNull(engine.getSession(idle.getSessionId()));
        assertSame(session, engine.getSession(session.getSessionId()), "the session with a request stays");
        release.countDown();
        BoundedWait.join(running);
        BoundedWait.join(waiting);
        assertEquals("1", first[0]);
        assertEquals("1", second[0]);
        assertTrue(session.getLastAccessTime() >= whileRunning, "the session idles from the end of its request");
        assertEquals(1, openTransactions(), "the transaction the request opened is still the session's");
        perform(session, "COMMIT");
        assertEquals("1 ;; 5 ;; 6", say(engine.createSession(), "SELECT k FROM d.PUBLIC.t ORDER BY k"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionStartedUnderAnEndedSessionsIdKeepsItsPlace(final boolean parallelWrites) {
        start(parallelWrites);
        final String id = session.getSessionId();
        engine.getSessionManager().removeSession(id);
        final SessionContext next = engine.getOrCreateSession(id);
        perform(next, "SELECT 2");
        engine.endSession(session);
        assertSame(next, engine.getSession(id), "the end of the earlier session leaves the later one");
        assertEquals("2", say(next, "SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))"));
        assertEquals(REFUSED_GONE, say(session, "SELECT 1"));
    }
}
