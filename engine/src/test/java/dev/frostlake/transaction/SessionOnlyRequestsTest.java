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
import dev.frostlake.executor.SessionOnlyRequest;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement that changes nothing but its own session - USE, SET, UNSET, ALTER SESSION - shares the engine: it runs
 * while another session's query is still running, where a statement that takes the engine alone would wait for that
 * query to end. The query stops inside a function until the other session's statements have run.
 */
public class SessionOnlyRequestsTest {

    private static final long PATIENCE_SECONDS = 20;

    private static volatile CountDownLatch reading;
    private static volatile CountDownLatch done;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the long query calls: it stops until the other session is done. */
    public static int hold(final int value) {
        reading.countDown();
        try {
            done.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        engine = new ConcurrentDatabaseEngine(new EngineConfig(new Properties()));
        reading = new CountDownLatch(1);
        done = new CountDownLatch(1);
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("CREATE SCHEMA d.other", session);
        engine.execute("CREATE WAREHOUSE wh", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", session);
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
            + "class H { "
            + "public static int f(int x) { return dev.frostlake.transaction.SessionOnlyRequestsTest.hold(x); } } $$",
            session);
    }

    @AfterEach
    public void tearDown() {
        done.countDown();
        engine.shutdown();
    }

    private Object value(final SessionContext in, final String sql) {
        return engine.executeQuery(sql, in).getRows().get(0).getValues().get(0);
    }

    @Test
    public void whatChangesTheSessionAloneIsACandidate() {
        assertTrue(SessionOnlyRequest.candidate("USE DATABASE d"));
        assertTrue(SessionOnlyRequest.candidate("USE SCHEMA d.other"));
        assertTrue(SessionOnlyRequest.candidate("USE d.other"));
        assertTrue(SessionOnlyRequest.candidate("USE WAREHOUSE wh"));
        assertTrue(SessionOnlyRequest.candidate("USE ROLE SYSADMIN"));
        assertTrue(SessionOnlyRequest.candidate("USE SECONDARY ROLES ALL"));
        assertTrue(SessionOnlyRequest.candidate("SET v = 1"));
        assertTrue(SessionOnlyRequest.candidate("SET (a, b) = (1, 2)"));
        assertTrue(SessionOnlyRequest.candidate("SET v = (SELECT COUNT(*) FROM t)"));
        assertTrue(SessionOnlyRequest.candidate("UNSET v"));
        assertTrue(SessionOnlyRequest.candidate("ALTER SESSION SET QUERY_TAG = 'x', TIMEZONE = 'UTC'"));
        assertTrue(SessionOnlyRequest.candidate("ALTER SESSION UNSET QUERY_TAG"));
    }

    @Test
    public void whatMayReachMoreIsNone() {
        assertFalse(SessionOnlyRequest.candidate("ALTER SESSION SET AUTOCOMMIT = FALSE"));
        assertFalse(SessionOnlyRequest.candidate("ALTER SESSION SET QUERY_TAG = 'x', AUTOCOMMIT = TRUE"));
        assertFalse(SessionOnlyRequest.candidate("ALTER SESSION UNSET AUTOCOMMIT"));
        assertFalse(SessionOnlyRequest.candidate("ALTER ACCOUNT SET TIMEZONE = 'UTC'"));
        assertFalse(SessionOnlyRequest.candidate("SET v = 1; SET w = 2"));
        assertFalse(SessionOnlyRequest.candidate("SET v = (SELECT SYSTEM$WAIT(1))"));
        assertFalse(SessionOnlyRequest.candidate("CREATE TABLE u (k INT)"));
        assertFalse(SessionOnlyRequest.candidate("this is not sql"));
    }

    @Test
    public void sessionStatementsRunWhileAnotherSessionsQueryRuns() throws InterruptedException {
        final SessionContext other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
        engine.execute("USE ROLE ACCOUNTADMIN", session);
        final Object roleBefore = value(session, "SELECT CURRENT_ROLE()");
        final AtomicReference<RuntimeException> failed = new AtomicReference<RuntimeException>();
        final Thread query = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("SELECT hold(k) FROM t", session);
                } catch (final RuntimeException e) {
                    failed.set(e);
                }
            }
        });
        query.start();
        assertTrue(reading.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the query is running");
        final Thread statements = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute("USE SCHEMA d.other", other);
                    engine.execute("USE WAREHOUSE wh", other);
                    engine.execute("USE ROLE SYSADMIN", other);
                    engine.execute("USE SECONDARY ROLES NONE", other);
                    engine.execute("SET v = (SELECT COUNT(*) FROM d.PUBLIC.t)", other);
                    engine.execute("SET (a, b) = (1, 'two')", other);
                    engine.execute("UNSET a", other);
                    engine.execute("ALTER SESSION SET QUERY_TAG = 'mine'", other);
                } catch (final RuntimeException e) {
                    failed.set(e);
                }
            }
        });
        statements.start();
        statements.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS) / 2);
        final boolean ranBeside = !statements.isAlive();
        done.countDown();
        BoundedWait.join(statements);
        BoundedWait.join(query);

        assertNull(failed.get(), "no statement failed");
        assertTrue(ranBeside, "the session's statements ran while the other session's query was still running");
        assertEquals("OTHER", value(other, "SELECT CURRENT_SCHEMA()"));
        assertEquals("WH", value(other, "SELECT CURRENT_WAREHOUSE()"));
        assertEquals("SYSADMIN", value(other, "SELECT CURRENT_ROLE()"));
        assertEquals(roleBefore, value(session, "SELECT CURRENT_ROLE()"), "the other session keeps its own role");
        assertEquals(3L, ((Number) value(other, "SELECT $v")).longValue());
        assertEquals("two", value(other, "SELECT $b"));
        assertEquals("PUBLIC", value(session, "SELECT CURRENT_SCHEMA()"), "the other session keeps its own schema");
    }
}
