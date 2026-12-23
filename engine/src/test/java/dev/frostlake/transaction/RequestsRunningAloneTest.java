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

package dev.frostlake.transaction;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The requests that run alone, with every other session's request waiting for them: a query whose function draws
 * from a sequence, a DML statement that computes such a function where sessions write in parallel, and a statement
 * that changes its session alone on an engine that logs it. The other session acts from inside a function the request
 * calls, and is seen waiting for the engine there; it goes on once the request has ended.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class RequestsRunningAloneTest {

    private static final long PATIENCE_SECONDS = 60;

    private static ConcurrentDatabaseEngine shared;
    private static SessionContext other;
    private static String otherStatement;
    private static volatile Thread acting;
    private static volatile boolean waited;
    private static volatile boolean ended;

    @TempDir
    Path dir;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the request's function does on its first call: another session begins its statement. */
    public static int poke(final int value) {
        if (acting == null) {
            final Thread begun = new Thread(new Runnable() {
                @Override
                public void run() {
                    shared.execute(otherStatement, other);
                }
            });
            acting = begun;
            begun.start();
            final long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
            while (!waited && !ended && System.nanoTime() < giveUp) {
                waited = waitsForTheEngine(begun);
                ended = !begun.isAlive();
                Thread.yield();
            }
        }
        return value;
    }

    /** Whether a thread stands parked in a lock the engine's access to itself takes. */
    private static boolean waitsForTheEngine(final Thread thread) {
        final Thread.State state = thread.getState();
        if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
            return false;
        }
        final StackTraceElement[] frames = thread.getStackTrace();
        boolean parked = false;
        for (final StackTraceElement frame : frames) {
            if (frame.getClassName().startsWith("java.util.concurrent.locks.")) {
                parked = true;
            } else if (parked && "dev.frostlake.EngineAccess".equals(frame.getClassName())) {
                return true;
            }
        }
        return false;
    }

    private void start(final boolean parallelWrites, final boolean logged) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        if (logged) {
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        }
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        shared = engine;
        acting = null;
        waited = false;
        ended = false;
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("CREATE TABLE u (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2)", session);
        engine.execute("CREATE SEQUENCE drawn", session);
        engine.execute("CREATE FUNCTION draws() RETURNS NUMBER AS 'SELECT drawn.NEXTVAL'", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static int f(int x) { return dev.frostlake.transaction.RequestsRunningAloneTest.poke(x); "
            + "} } $$", session);
        other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    private void assertTheOtherWaitedAndWentOn() throws InterruptedException {
        assertTrue(waited, "the other session's statement waited for the engine; ended meanwhile: " + ended);
        BoundedWait.join(acting);
    }

    @Test
    public void aQueryWhoseFunctionDrawsFromASequence() throws InterruptedException {
        start(false, false);
        otherStatement = "SELECT COUNT(*) FROM t";
        assertEquals(2L, number(session, "SELECT draws() + poke(1)"));
        assertTheOtherWaitedAndWentOn();
    }

    @Test
    public void aStatementWritingInParallelThatComputesSuchAFunction() throws InterruptedException {
        start(true, false);
        otherStatement = "INSERT INTO u VALUES (7)";
        engine.execute("INSERT INTO t SELECT draws() + poke(k) + 100 FROM t", session);
        assertTheOtherWaitedAndWentOn();
        assertEquals(4L, number(session, "SELECT COUNT(*) FROM t"));
        assertEquals(7L, number(session, "SELECT SUM(k) FROM u"));
    }

    @Test
    public void aStatementChangingItsSessionAloneWhereItIsLogged() throws InterruptedException {
        start(false, true);
        otherStatement = "SELECT COUNT(*) FROM t";
        engine.execute("SET seen = (SELECT poke(5))", session);
        assertTheOtherWaitedAndWentOn();
        assertEquals(5L, number(session, "SELECT $seen"));
    }
}
