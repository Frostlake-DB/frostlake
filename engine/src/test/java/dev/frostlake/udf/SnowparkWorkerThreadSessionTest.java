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

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A statement a Java handler's worker thread sends runs in the handler's session: an unqualified name is read
 * where the session stands, a USE the handler ran before is followed, and the session's own temporary table is
 * there. With sessions that run their statements beside each other and with ones that do not.
 */
public class SnowparkWorkerThreadSessionTest {

    private static final String PROCEDURE = """
        CREATE PROCEDURE threaded() RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = '11'
        PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' EXECUTE AS CALLER AS $$
        import com.snowflake.snowpark_java.Session;
        class H {
            public String run(final Session s) throws Exception {
                s.sql("CREATE OR REPLACE TEMPORARY TABLE mine (k INT)").collect();
                s.sql("INSERT INTO mine VALUES (7)").collect();
                s.sql("USE SCHEMA d.other").collect();
                final StringBuilder out = new StringBuilder();
                final Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            out.append(s.sql("SELECT COUNT(*) FROM here").collect()[0].get(0)).append(',');
                            out.append(s.sql("SELECT CURRENT_SCHEMA()").collect()[0].get(0)).append(',');
                            out.append(s.sql("SELECT SUM(k) FROM d.public.mine").collect()[0].get(0));
                            s.sql("INSERT INTO here VALUES (3)").collect();
                        } catch (final RuntimeException failed) {
                            out.append("failed: ").append(failed.getMessage());
                        }
                    }
                });
                worker.start();
                worker.join(60000L);
                return out.toString();
            }
        }
        $$
        """;

    private void workerRunsInTheSession(final boolean beside) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE DATABASE d", session);
            engine.execute("CREATE SCHEMA d.other", session);
            engine.execute("CREATE TABLE d.other.here (k INT)", session);
            engine.execute("INSERT INTO d.other.here VALUES (1), (2)", session);
            engine.execute("USE d.PUBLIC", session);
            engine.execute(PROCEDURE, session);

            final Object answered = engine.executeQuery("CALL threaded()", session).getRows().get(0).getValues()
                .get(0);

            assertEquals("2,OTHER,7", String.valueOf(answered));
            assertEquals(3L, ((Number) engine.executeQuery("SELECT COUNT(*) FROM d.other.here", session).getRows()
                .get(0).getValues().get(0)).longValue());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void besideOtherSessions() {
        workerRunsInTheSession(true);
    }

    @Test
    public void oneRequestAtATime() {
        workerRunsInTheSession(false);
    }
}
