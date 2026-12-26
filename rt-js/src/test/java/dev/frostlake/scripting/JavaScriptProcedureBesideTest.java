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
 * A CALL of a JavaScript procedure runs its statements beside other sessions' requests
 * ({@code concurrency.parallelWrites}): each statement the handler sends takes what it needs of the engine as it
 * begins, as a SQL procedure's does. The procedure's query stops inside a function until another session has read
 * and written, which a procedure that held the engine alone would keep waiting.
 */
public class JavaScriptProcedureBesideTest {

    private static final long PATIENCE_SECONDS = 20;

    private static volatile CountDownLatch inside;
    private static volatile CountDownLatch done;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the procedure's query calls: it stops until the other session is done. */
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
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
            + "class H { "
            + "public static int f(int x) { return dev.frostlake.scripting.JavaScriptProcedureBesideTest.hold(x); } } "
            + "$$", session);
        engine.execute("""
            CREATE PROCEDURE work() RETURNS FLOAT LANGUAGE JAVASCRIPT AS $$
                snowflake.execute({sqlText: 'INSERT INTO t VALUES (4)'});
                var held = snowflake.execute({sqlText: 'SELECT hold(1)'});
                snowflake.execute({sqlText: 'CREATE OR REPLACE TEMPORARY TABLE mine AS SELECT k FROM t'});
                snowflake.execute({sqlText: 'UPDATE t SET k = k + 10 WHERE k IN (SELECT k FROM mine)'});
                var rs = snowflake.execute({sqlText: 'SELECT SUM(k) FROM t'});
                rs.next();
                return rs.getColumnValue(1);
            $$
            """, session);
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
    public void anotherSessionReadsAndWritesWhileTheProcedureRuns() throws InterruptedException {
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
        assertTrue(inside.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the procedure's query is running");
        final AtomicReference<Long> seen = new AtomicReference<Long>();
        final Thread beside = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    seen.set(Long.valueOf(number(other, "SELECT COUNT(*) FROM t")));
                    engine.execute("INSERT INTO other VALUES (1)", other);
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
        assertTrue(ranBeside, "the other session's statements ran while the procedure was still running");
        assertEquals(4L, seen.get().longValue(), "the other session read the row the procedure had stored");
        assertEquals(50L, answered.get().longValue(), "the procedure answers the sum its statements left");
        assertEquals(1L, number(session, "SELECT COUNT(*) FROM other"));
    }
}
