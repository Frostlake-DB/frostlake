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
import dev.frostlake.rt.py.PythonRuntime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Threads share interpreters: one is taken as a statement first runs Python and let go as the statement ends, so
 * statements run one after another on many threads use the same interpreter, and as many are built as statements
 * ran Python at once. A server's request threads each kept one of their own for good.
 */
public class PythonInterpretersSharedTest {

    private ConcurrentDatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", session);
        engine.execute("""
            CREATE PROCEDURE total(n INT) RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            def run(session, n):
                return session.sql('SELECT SUM(k) FROM d.public.t').collect()[0][0] + n
            $$
            """, session);
        engine.execute("""
            CREATE FUNCTION twice(x INT) RETURNS INT LANGUAGE PYTHON RUNTIME_VERSION = '3.11' HANDLER = 'f' AS $$
            def f(x):
                return x * 2
            $$
            """, session);
        // The interpreter these statements were made on is idle from here.
        engine.executeQuery("CALL total(0)", session);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void threadsThatRunOneAfterAnotherUseOneInterpreter() throws InterruptedException {
        final int built = PythonRuntime.builtInterpreters();
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        for (int i = 0; i < 12; i++) {
            final int turn = i;
            final Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final SessionContext session = engine.createSession();
                        engine.execute("USE d.PUBLIC", session);
                        assertEquals(6L + turn, number(session, "CALL total(" + turn + ")"));
                        assertEquals(12L, number(session, "SELECT SUM(twice(k)) FROM t"));
                    } catch (final Throwable e) {
                        failed.set(e);
                    }
                }
            });
            thread.start();
            BoundedWait.join(thread);
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(built, PythonRuntime.builtInterpreters(), "twelve threads in turn built no interpreter");
    }

    @Test
    public void threadsThatRunAtOnceBuildNoMoreThanTheyAre() throws InterruptedException {
        final int built = PythonRuntime.builtInterpreters();
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final List<Thread> threads = new ArrayList<Thread>();
        for (int i = 0; i < 4; i++) {
            final int turn = i;
            final Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final SessionContext session = engine.createSession();
                        engine.execute("USE d.PUBLIC", session);
                        for (int round = 0; round < 10; round++) {
                            assertEquals(6L + turn, number(session, "CALL total(" + turn + ")"));
                            assertEquals(12L, number(session, "SELECT SUM(twice(k)) FROM t"));
                        }
                    } catch (final Throwable e) {
                        failed.set(e);
                    }
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
        final int more = PythonRuntime.builtInterpreters() - built;
        assertTrue(more <= 4, "four threads at once built " + more + " interpreters");
    }
}
