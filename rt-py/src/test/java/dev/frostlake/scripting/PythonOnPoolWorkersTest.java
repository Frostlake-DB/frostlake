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
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Python runs on the workers of the JVM's common pool, where a parallel stream's statements run: a worker forgets its
 * thread-locals after each of its tasks, the interpreter's own among them, and the next statement it runs may meet an
 * interpreter it has run before.
 */
public class PythonOnPoolWorkersTest {

    private static final int TASKS = 200;

    private ConcurrentDatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new ConcurrentDatabaseEngine(new EngineConfig(new Properties()));
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        // A wait is where the interpreter asks for what it keeps on the thread.
        engine.execute("""
            CREATE PROCEDURE rests(n INT) RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            import time
            def run(session, n):
                time.sleep(0.001)
                return n + 1
            $$
            """, session);
        engine.execute("""
            CREATE FUNCTION rested(n INT) RETURNS INT LANGUAGE PYTHON RUNTIME_VERSION = '3.11' HANDLER = 'f' AS $$
            import time
            def f(n):
                time.sleep(0.001)
                return n + 1
            $$
            """, session);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void onWorkers(final String before, final String after) throws InterruptedException {
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        for (int i = 0; i < TASKS && failed.get() == null; i++) {
            final int turn = i;
            final CountDownLatch done = new CountDownLatch(1);
            ForkJoinPool.commonPool().execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        final SessionContext session = engine.createSession();
                        engine.execute("USE d.PUBLIC", session);
                        assertEquals(turn + 1L, ((Number) engine.executeQuery(before + turn + after, session).getRows()
                            .get(0).getValues().get(0)).longValue());
                    } catch (final Throwable e) {
                        failed.set(e);
                    } finally {
                        done.countDown();
                    }
                }
            });
            // Not the task's own get or join, which would run it on this thread.
            BoundedWait.await(done);
        }
        assertNull(failed.get(), String.valueOf(failed.get()));
    }

    @Test
    public void aProcedureRunsOnAWorkerThatForgotItsThreadLocals() throws InterruptedException {
        onWorkers("CALL rests(", ")");
    }

    @Test
    public void aFunctionRunsOnAWorkerThatForgotItsThreadLocals() throws InterruptedException {
        onWorkers("SELECT rested(", ")");
    }
}
