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
import dev.frostlake.DatabaseEngine;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The idle sweep beside a statement of another session that keeps the engine: the sweep ends the idle sessions for
 * their clients and comes back, round after round, although none of their transactions can be rolled back before
 * that statement is over. What they left is rolled back and dropped once the engine is free. A session with a
 * request in flight, and a session a client started under an ended session's id, are not ended.
 *
 * <p>The sweep's round is called on a thread of the test's own, as its timer calls it. Each case runs with
 * sessions' statements one at a time and computed beside each other.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class IdleSweepBesideHeldEngineTest {

    private static final String REFUSED_GONE = "REFUSED " + SessionDirectory.SESSION_GONE;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private ConcurrentDatabaseEngine engine;
    private DatabaseEngine shared;

    /** What the held statement calls: it stays here until the test lets it go on. */
    public static int hold(final int value) {
        reached.countDown();
        stay();
        return value;
    }

    private static void stay() {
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
    }

    private static EngineConfig config(final boolean parallelWrites) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return config;
    }

    private void start(final boolean parallelWrites) {
        engine = new ConcurrentDatabaseEngine(config(parallelWrites));
        prepare();
    }

    private void prepare() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final SessionContext setup = engine.createSession();
        perform(setup, "CREATE DATABASE d");
        perform(setup, "CREATE TABLE d.PUBLIC.t (k INT)");
        perform(setup, "INSERT INTO d.PUBLIC.t VALUES (1)");
        perform(setup, """
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.http.IdleSweepBesideHeldEngineTest.hold(x); } } $$""");
        engine.endSession(setup);
    }

    @AfterEach
    public void tearDown() {
        if (release != null) {
            release.countDown();
        }
        if (engine != null) {
            engine.shutdown();
        }
        if (shared != null) {
            shared.shutdown();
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

    private static Thread started(final String name, final Runnable work) {
        final Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** A session that sits idle with a transaction open and a temporary table of its own. */
    private SessionContext idleSessionLeavingWork(final int row) {
        final SessionContext idle = engine.createSession();
        perform(idle, "USE SCHEMA d.PUBLIC");
        perform(idle, "CREATE TEMPORARY TABLE kept (a INT)");
        perform(idle, "BEGIN");
        perform(idle, "INSERT INTO t VALUES (" + row + ")");
        return idle;
    }

    /** Keeps the engine alone, as a statement that changes the catalog holds it, until the test lets it go. */
    private Thread engineKeptAlone() throws InterruptedException {
        final Thread keeper = started("statement keeping the engine", new Runnable() {
            @Override
            public void run() {
                engine.getEngine().accessIfMade().runAlone(new Runnable() {
                    @Override
                    public void run() {
                        reached.countDown();
                        stay();
                    }
                });
            }
        });
        BoundedWait.await(reached);
        return keeper;
    }

    /** One round of the sweep on a thread of its own, as the timer runs it: how many sessions it found idle. */
    private int sweepRound() throws InterruptedException {
        final AtomicInteger found = new AtomicInteger(-1);
        final Thread sweep = started("idle sweep", new Runnable() {
            @Override
            public void run() {
                found.set(engine.getSessionManager().sweepIdle(-1L));
            }
        });
        BoundedWait.join(sweep);
        return found.get();
    }

    /** How many transactions stand open under a session's number. */
    private int openTransactions(final long number) {
        int open = 0;
        for (final Transaction transaction : engine.getEngine().getTransactionManager().getActiveTransactions()) {
            if (transaction.getSessionNumber() != null && transaction.getSessionNumber().longValue() == number) {
                open++;
            }
        }
        return open;
    }

    /** Waits until nothing of an ended session is left; fails where its transaction or its table stays. */
    private void awaitNothingLeft(final SessionContext ended) {
        final long number = ended.getSettings().getSessionNumber();
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (openTransactions(number) > 0 || engine.getEngine().holdsTemporaryObjectsOf(number)
                || engine.getEngine().getSessionDirectory().find(number) != null) {
            if (System.nanoTime() > deadline) {
                fail("The ended session's transaction or temporary table was still there after two minutes");
            }
            Thread.yield();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theSweepEndsIdleSessionsWhileAnotherSessionsStatementKeepsTheEngine(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final SessionContext first = idleSessionLeavingWork(7);
        final long firstNumber = first.getSettings().getSessionNumber();
        final Thread keeper = engineKeptAlone();
        assertEquals(1, sweepRound(), "the sweep judged the idle session and came back");
        // Ended for its clients at once: no request of it runs, and the server holds no session under its id.
        assertEquals(REFUSED_GONE, say(first, "SELECT 1"));
        assertNull(engine.getSession(first.getSessionId()));
        // What it left is still there: rolling it back needs the engine.
        assertEquals(1, openTransactions(firstNumber));
        // The next round ends the session that went idle meanwhile, the first one's end still owed.
        final SessionContext second = engine.createSession();
        final SessionContext startedAgain = engine.getOrCreateSession(first.getSessionId());
        assertEquals(2, sweepRound(), "the sweep went on while an earlier end waited for the engine");
        assertEquals(REFUSED_GONE, say(second, "SELECT 1"));
        assertEquals(REFUSED_GONE, say(startedAgain, "SELECT 1"));
        final SessionContext later = engine.getOrCreateSession(first.getSessionId());
        assertEquals(1, openTransactions(firstNumber));
        release.countDown();
        BoundedWait.join(keeper);
        awaitNothingLeft(first);
        // The session a client started under the ended session's id since is not the one that ended.
        assertSame(later, engine.getSession(first.getSessionId()));
        perform(later, "ALTER SESSION SET LOCK_TIMEOUT = 1");
        assertEquals("1", say(later, "SELECT k FROM d.PUBLIC.t ORDER BY k"));
        assertEquals("1|0", say(later, "UPDATE d.PUBLIC.t SET k = 1 WHERE k = 1"), "the table is held by nobody");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theSweepLeavesTheSessionWhoseStatementKeepsTheEngine(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final SessionContext idle = idleSessionLeavingWork(7);
        final SessionContext busy = engine.createSession();
        perform(busy, "USE SCHEMA d.PUBLIC");
        perform(busy, "BEGIN");
        final String[] answer = new String[1];
        final Thread running = started("statement in flight", new Runnable() {
            @Override
            public void run() {
                answer[0] = say(busy, "INSERT INTO t SELECT hold(2)");
            }
        });
        BoundedWait.await(reached);
        assertEquals(1, sweepRound(), "the sweep ended the idle session only, and came back");
        assertEquals(REFUSED_GONE, say(idle, "SELECT 1"));
        assertSame(busy, engine.getSession(busy.getSessionId()));
        release.countDown();
        BoundedWait.join(running);
        assertEquals("1", answer[0]);
        awaitNothingLeft(idle);
        perform(busy, "COMMIT");
        assertEquals("1 ;; 2", say(busy, "SELECT k FROM t ORDER BY k"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aWrapperThatStopsEndsTheSessionsTheSweepFoundIdleFirst(final boolean parallelWrites)
            throws InterruptedException {
        shared = new DatabaseEngine(config(parallelWrites));
        engine = ConcurrentDatabaseEngine.sharing(shared);
        prepare();
        final SessionContext idle = idleSessionLeavingWork(7);
        final long number = idle.getSettings().getSessionNumber();
        final Thread keeper = engineKeptAlone();
        assertEquals(1, sweepRound());
        final ConcurrentDatabaseEngine stopping = engine;
        final Thread stop = started("wrapper stopping", new Runnable() {
            @Override
            public void run() {
                stopping.shutdown();
            }
        });
        // The engine goes on serving its other clients: the wrapper is not done before the session's transaction is.
        for (int attempt = 0; stop.getState() != Thread.State.BLOCKED && stop.getState() != Thread.State.WAITING;
                attempt++) {
            assertTrue(stop.isAlive() && attempt < 30000, "the wrapper stopped and left an idle session's work");
            Thread.sleep(2L);
        }
        assertEquals(1, openTransactions(number));
        release.countDown();
        BoundedWait.join(keeper);
        BoundedWait.join(stop);
        engine = null;
        int open = 0;
        for (final Transaction transaction : shared.getTransactionManager().getActiveTransactions()) {
            if (transaction.getSessionNumber() != null && transaction.getSessionNumber().longValue() == number) {
                open++;
            }
        }
        assertEquals(0, open, "the stopped wrapper left no transaction of its sessions");
        assertFalse(shared.holdsTemporaryObjectsOf(number));
        assertEquals("1", String.valueOf(shared.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t").getRows().get(0)
            .getValue(0)));
    }
}
