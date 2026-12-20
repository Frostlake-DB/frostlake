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
package dev.frostlake.udf;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Java handler whose class cannot be initialized - its static initializer raises - fails its statement as one that
 * raises does, and leaves the session its open transaction: the transaction's locks go as the session ends it.
 */
public class HandlerClassInitializationTest {

    private static final String BROKEN = """
        HANDLER = 'H.f' AS $$
        class H {
            static final int BOUND = Integer.parseInt("none");
            public static int f(%s) { return BOUND; }
        }
        $$
        """;

    private ConcurrentDatabaseEngine engine;

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void failsAsAStatement(final boolean beside, final String failing) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        final SessionContext session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1)", session);
        engine.execute("CREATE FUNCTION fn(x INT) RETURNS INT LANGUAGE JAVA " + BROKEN.formatted("int x"), session);
        engine.execute("CREATE PROCEDURE pr() RETURNS INT LANGUAGE JAVA RUNTIME_VERSION = '11' PACKAGES = "
            + "('com.snowflake:snowpark:latest') " + BROKEN.formatted("com.snowflake.snowpark_java.Session s"),
            session);

        engine.execute("BEGIN", session);
        engine.execute("UPDATE t SET k = 5", session);
        final RuntimeException failed = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(failing, session);
            }
        });
        assertTrue(failed.getMessage().contains("java.lang.ExceptionInInitializerError"), failed.getMessage());
        assertTrue(session.isInTransaction(), "the transaction is the session's still");
        engine.execute("ROLLBACK", session);

        final SessionContext other = engine.createSession();
        engine.execute("ALTER SESSION SET LOCK_TIMEOUT = 1", other);
        engine.execute("UPDATE d.public.t SET k = k + 1", other);
        assertEquals("2", String.valueOf(engine.executeQuery("SELECT k FROM d.public.t", other).getRows().get(0)
            .getValue(0)));
    }

    @Test
    public void ofAFunction() {
        failsAsAStatement(false, "SELECT fn(k) FROM t");
    }

    @Test
    public void ofAFunctionBesideOtherSessions() {
        failsAsAStatement(true, "INSERT INTO t SELECT fn(k) FROM t");
    }

    @Test
    public void ofAProcedure() {
        failsAsAStatement(false, "CALL pr()");
    }

    @Test
    public void ofAProcedureBesideOtherSessions() {
        failsAsAStatement(true, "CALL pr()");
    }
}
