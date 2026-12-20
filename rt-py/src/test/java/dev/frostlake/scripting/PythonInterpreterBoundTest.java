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
package dev.frostlake.scripting;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.rt.py.PythonRuntime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The interpreters Python routines run on are bounded ({@code python.maxInterpreters}): with every one in use, a
 * procedure of another session waits for one to be let go instead of building its own, a statement that cannot
 * wait - a query calling a Python function, which holds part of the engine - still runs, on an interpreter that
 * is closed as the query ends, and a block that called
 * a Python function lets its interpreter go between two of its statements where another statement waits for one.
 */
public class PythonInterpreterBoundTest {

    private static final long PATIENCE_SECONDS = 120;

    /** Counted down as the first procedure's query reaches the function that holds it; and what lets it go on. */
    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    /** The same for the two places a block is held at, by the place's number. */
    private static volatile CountDownLatch[] reachedAt;
    private static volatile CountDownLatch[] releaseAt;

    private ConcurrentDatabaseEngine engine;
    private SessionContext first;
    private SessionContext second;

    /** What the held procedure's query calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        release.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return value;
    }

    /** What a held block's query calls at one of its two places. */
    public static int holdAt(final int place) throws InterruptedException {
        reachedAt[place].countDown();
        releaseAt[place].await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        return place;
    }

    @BeforeEach
    public void setUp() {
        reachedAt = new CountDownLatch[] {new CountDownLatch(1), new CountDownLatch(1)};
        releaseAt = new CountDownLatch[] {new CountDownLatch(1), new CountDownLatch(1)};
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        properties.setProperty(EngineConfig.PROP_PYTHON_MAX_INTERPRETERS, "1");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        first = engine.createSession();
        engine.execute("CREATE DATABASE d", first);
        engine.execute("USE d.PUBLIC", first);
        engine.execute("CREATE TABLE t (k INT)", first);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", first);
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.scripting.PythonInterpreterBoundTest.hold(x); } } $$", first);
        engine.execute("CREATE FUNCTION hold_at(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H { "
            + "public static int f(int x) throws Exception { "
            + "return dev.frostlake.scripting.PythonInterpreterBoundTest.holdAt(x); } } $$", first);
        engine.execute("""
            CREATE PROCEDURE held(n INT) RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            def run(session, n):
                return session.sql('SELECT hold(' + str(n) + ')').collect()[0][0] + 100
            $$
            """, first);
        engine.execute("""
            CREATE PROCEDURE total(n INT) RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            def run(session, n):
                return session.sql('SELECT SUM(k) FROM d.public.t').collect()[0][0] + n
            $$
            """, first);
        engine.execute("""
            CREATE FUNCTION twice(x INT) RETURNS INT LANGUAGE PYTHON RUNTIME_VERSION = '3.11' HANDLER = 'f' AS $$
            def f(x):
                return x * 2
            $$
            """, first);
        // At least one interpreter is built and idle from here.
        assertEquals(6L, number(first, "CALL total(0)"));
        second = engine.createSession();
        engine.execute("USE d.PUBLIC", second);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        releaseAt[0].countDown();
        releaseAt[1].countDown();
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    /** Runs a statement on a thread of its own; its answer and its failure are kept. */
    private Thread running(final SessionContext in, final String sql, final AtomicLong answer,
                           final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answer.set(number(in, sql));
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    /** Until a statement waits for an interpreter, for as long as the thread running it lives. */
    private static void awaitWaiting(final Thread statement) throws InterruptedException {
        final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (PythonRuntime.waitingStatements() == 0 && statement.isAlive() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertTrue(PythonRuntime.waitingStatements() > 0, "the statement waits for an interpreter");
    }

    /** Every idle interpreter but those the bound allows is taken out of play by holding procedures on it. */
    @Test
    public void aProcedureWaitsForAnInterpreterInsteadOfBuildingOne() throws InterruptedException {
        // Hold every interpreter there is: the bound is one, and tests before this one may have left more idle.
        final int idle = PythonRuntime.idleInterpreters();
        reached = new CountDownLatch(idle);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong[] heldAnswers = new AtomicLong[idle];
        final Thread[] holders = new Thread[idle];
        for (int i = 0; i < idle; i++) {
            final SessionContext session = engine.createSession();
            engine.execute("USE d.PUBLIC", session);
            heldAnswers[i] = new AtomicLong();
            holders[i] = running(session, "CALL held(" + i + ")", heldAnswers[i], failed);
        }
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "every interpreter is in use");
        assertEquals(0, PythonRuntime.idleInterpreters());
        final int built = PythonRuntime.builtInterpreters();

        final AtomicLong answer = new AtomicLong();
        final Thread waiting = running(second, "CALL total(7)", answer, failed);
        awaitWaiting(waiting);
        // It can only end once a holder has let its interpreter go.
        release.countDown();
        waiting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        for (final Thread holder : holders) {
            holder.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(13L, answer.get());
        for (int i = 0; i < idle; i++) {
            assertEquals(100L + i, heldAnswers[i].get());
        }
        assertEquals(built, PythonRuntime.builtInterpreters(), "the procedure that waited built no interpreter");
    }

    @Test
    public void aProcedureThatWaitsIsToldWhenNoInterpreterIsLeft() throws InterruptedException {
        engine.execute("""
            CREATE PROCEDURE ends(n INT) RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            import os
            def run(session, n):
                session.sql('SELECT hold(' + str(n) + ')').collect()
                os._exit(1)
            $$
            """, first);
        final int idle = PythonRuntime.idleInterpreters();
        reached = new CountDownLatch(idle);
        final Thread[] holders = new Thread[idle];
        final List<AtomicReference<Throwable>> ended = new ArrayList<AtomicReference<Throwable>>();
        for (int i = 0; i < idle; i++) {
            final SessionContext session = engine.createSession();
            engine.execute("USE d.PUBLIC", session);
            ended.add(new AtomicReference<Throwable>());
            holders[i] = running(session, "CALL ends(" + i + ")", new AtomicLong(), ended.get(i));
        }
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "every interpreter is in use");
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong answer = new AtomicLong();
        final Thread waiting = running(second, "CALL total(7)", answer, failed);
        awaitWaiting(waiting);
        // An interpreter its routine ended is thrown away: none comes back, and one may be built in its place.
        release.countDown();
        waiting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS / 2));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(13L, answer.get(), "it was given an interpreter well before its patience ran out");
        for (int i = 0; i < idle; i++) {
            holders[i].join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            assertNotNull(ended.get(i).get());
        }
    }

    @Test
    public void aQueryThatCannotWaitStillRuns() throws InterruptedException {
        final int idle = PythonRuntime.idleInterpreters();
        reached = new CountDownLatch(idle);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread[] holders = new Thread[idle];
        for (int i = 0; i < idle; i++) {
            final SessionContext session = engine.createSession();
            engine.execute("USE d.PUBLIC", session);
            holders[i] = running(session, "CALL held(" + i + ")", new AtomicLong(), failed);
        }
        assertTrue(reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "every interpreter is in use");
        final int built = PythonRuntime.builtInterpreters();
        // The holders go on only after this query has answered: it is given an interpreter past the bound.
        assertEquals(12L, number(second, "SELECT SUM(twice(k)) FROM t"));
        assertTrue(PythonRuntime.builtInterpreters() > built, "it ran on an interpreter of its own");
        release.countDown();
        for (final Thread holder : holders) {
            holder.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertTrue(PythonRuntime.idleInterpreters() <= idle,
            "the interpreter built past the bound was closed as its statement ended, not kept");
    }

    @Test
    public void aBlockLetsItsInterpreterGoBetweenTwoStatements() throws InterruptedException {
        // As many blocks as there are interpreters: each calls a Python function, then stands in a query.
        final int idle = PythonRuntime.idleInterpreters();
        reachedAt = new CountDownLatch[] {new CountDownLatch(idle), new CountDownLatch(idle)};
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final AtomicLong[] blockAnswers = new AtomicLong[idle];
        final Thread[] blocks = new Thread[idle];
        for (int i = 0; i < idle; i++) {
            final SessionContext session = engine.createSession();
            engine.execute("USE d.PUBLIC", session);
            blockAnswers[i] = new AtomicLong();
            blocks[i] = running(session, """
                DECLARE
                  x INT;
                BEGIN
                  x := twice(1);
                  x := x + (SELECT hold_at(0));
                  x := x + (SELECT hold_at(1));
                  RETURN x;
                END""", blockAnswers[i], failed);
        }
        assertTrue(reachedAt[0].await(PATIENCE_SECONDS, TimeUnit.SECONDS), "every block holds an interpreter");
        assertEquals(0, PythonRuntime.idleInterpreters());
        final int built = PythonRuntime.builtInterpreters();

        final AtomicLong answer = new AtomicLong();
        final Thread waiting = running(second, "CALL total(7)", answer, failed);
        awaitWaiting(waiting);
        // The blocks go on to their next statement, and stand there: none of them has ended.
        releaseAt[0].countDown();
        assertTrue(reachedAt[1].await(PATIENCE_SECONDS, TimeUnit.SECONDS), "every block stands in its last query");
        waiting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(13L, answer.get(), "the procedure ran on an interpreter a block let go while it still ran");
        assertEquals(built, PythonRuntime.builtInterpreters(), "and built none");

        releaseAt[1].countDown();
        for (final Thread block : blocks) {
            block.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        for (int i = 0; i < idle; i++) {
            assertEquals(3L, blockAnswers[i].get());
        }
    }
}
