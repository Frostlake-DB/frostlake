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

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A CALL of a Python procedure runs its statements beside other sessions' requests
 * ({@code concurrency.parallelWrites}): each statement the handler's session sends takes what it needs of the
 * engine as it begins, and while the handler runs Python between two statements the request holds nothing. The
 * handler here stops between two statements until another session has read, written and created a table, which
 * takes the engine alone - a procedure that held anything would keep it waiting. A handler that starts a thread
 * holds the engine alone from there on, so the thread's statements run as they always did, in the
 * session of the handler that started it.
 */
public class PythonProcedureBesideTest {

    private static final long PATIENCE_SECONDS = 30;

    private static volatile CountDownLatch inside;
    private static volatile CountDownLatch done;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the handler calls between two statements: it stops until the other session is done. */
    public static int hold(final int value) {
        inside.countDown();
        try {
            done.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        inside = new CountDownLatch(1);
        done = new CountDownLatch(1);
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("CREATE TABLE other (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", session);
    }

    @AfterEach
    public void tearDown() {
        done.countDown();
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void anotherSessionTakesTheEngineWhileTheHandlerRunsPython() throws InterruptedException {
        engine.execute("""
            CREATE PROCEDURE work() RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' EXECUTE AS CALLER AS $$
            import java
            def run(session):
                session.sql('INSERT INTO t VALUES (4)').collect()
                java.type('dev.frostlake.scripting.PythonProcedureBesideTest').hold(1)
                session.sql('CREATE OR REPLACE TEMPORARY TABLE mine AS SELECT k FROM t').collect()
                session.sql('UPDATE t SET k = k + 10 WHERE k IN (SELECT k FROM mine)').collect()
                return session.sql('SELECT SUM(k) FROM t').collect()[0][0]
            $$
            """, session);
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        final AtomicReference<RuntimeException> failed = new AtomicReference<RuntimeException>();
        final AtomicReference<Long> answered = new AtomicReference<Long>();
        final Thread call = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answered.set(Long.valueOf(number(session, "CALL work()")));
                } catch (final RuntimeException e) {
                    failed.set(e);
                }
            }
        });
        call.start();
        assertTrue(inside.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the handler is between two statements");
        final AtomicReference<Long> seen = new AtomicReference<Long>();
        final Thread beside = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    seen.set(Long.valueOf(number(other, "SELECT COUNT(*) FROM t")));
                    engine.execute("INSERT INTO other VALUES (1)", other);
                    // A statement that takes the engine alone.
                    engine.execute("CREATE TABLE made_beside (k INT)", other);
                } catch (final RuntimeException e) {
                    failed.set(e);
                }
            }
        });
        beside.start();
        beside.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS) / 2);
        final boolean ranBeside = !beside.isAlive();
        done.countDown();
        BoundedWait.join(beside);
        BoundedWait.join(call);

        assertNull(failed.get(), "no statement failed");
        assertTrue(ranBeside, "the other session's statements ran while the handler was still running");
        assertEquals(4L, seen.get().longValue(), "the other session read the row the procedure had stored");
        assertEquals(50L, answered.get().longValue(), "the procedure answers the sum its statements left");
        assertEquals(1L, number(session, "SELECT COUNT(*) FROM other"));
        assertEquals(0L, number(session, "SELECT COUNT(*) FROM made_beside"));
    }

    @Test
    public void aHandlerThatStartsAThreadRunsTheThreadsStatements() {
        engine.execute("""
            CREATE PROCEDURE threaded() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            import threading
            def run(session):
                session.sql('INSERT INTO t VALUES (4)').collect()
                out = []
                def work():
                    try:
                        session.sql('INSERT INTO t VALUES (5)').collect()
                        out.append(str(session.sql('SELECT COUNT(*) FROM t').collect()[0][0]))
                    except BaseException as failed:
                        out.append('failed: ' + str(failed))
                worker = threading.Thread(target=work)
                worker.start()
                worker.join(60)
                session.sql('INSERT INTO t VALUES (6)').collect()
                return 'alive=' + str(worker.is_alive()) + ' out=' + ','.join(out)
            $$
            """, session);

        final Object answered = engine.executeQuery("CALL threaded()", session).getRows().get(0).getValues().get(0);

        assertEquals("alive=False out=5", String.valueOf(answered));
        assertEquals(6L, number(session, "SELECT COUNT(*) FROM t"));
        // The request let the engine go as it ended: the next one runs.
        assertEquals(21L, number(session, "SELECT SUM(k) FROM t"));
    }
}
