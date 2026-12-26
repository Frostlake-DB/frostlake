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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement a Python handler's worker thread sends runs in the handler's session: an unqualified name is read
 * where the session stands, a USE the handler ran before is followed, and the session's own temporary table is
 * there. With sessions that run their statements beside each other and with ones that do not.
 */
public class PythonWorkerThreadSessionTest {

    private static final String PROCEDURE = """
        CREATE PROCEDURE threaded() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
        PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' EXECUTE AS CALLER AS $$
        import threading
        def run(session):
            session.sql('CREATE OR REPLACE TEMPORARY TABLE mine (k INT)').collect()
            session.sql('INSERT INTO mine VALUES (7)').collect()
            session.sql('USE SCHEMA d.other').collect()
            out = []
            def work():
                try:
                    out.append(str(session.sql('SELECT COUNT(*) FROM here').collect()[0][0]))
                    out.append(str(session.sql('SELECT CURRENT_SCHEMA()').collect()[0][0]))
                    out.append(str(session.sql('SELECT SUM(k) FROM d.public.mine').collect()[0][0]))
                    session.sql('INSERT INTO here VALUES (3)').collect()
                except BaseException as failed:
                    out.append('failed: ' + str(failed))
            worker = threading.Thread(target=work)
            worker.start()
            worker.join(60)
            return ','.join(out)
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

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aTableAnotherSessionsTransactionHoldsIsRefused(final boolean beside) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext holder = engine.createSession();
            engine.execute("CREATE DATABASE d", holder);
            engine.execute("CREATE TABLE d.PUBLIC.t (k INT)", holder);
            engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)", holder);
            final SessionContext session = engine.createSession();
            engine.execute("USE d.PUBLIC", session);
            engine.execute("""
                CREATE PROCEDURE updating() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
                PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' EXECUTE AS CALLER AS $$
                import threading
                def run(session):
                    out = []
                    def work():
                        try:
                            session.sql('UPDATE d.public.t SET k = k + 10').collect()
                            out.append('updated')
                        except BaseException as failed:
                            out.append(str(failed))
                    worker = threading.Thread(target=work)
                    worker.start()
                    worker.join(60)
                    return ','.join(out)
                $$
                """, session);
            engine.execute("USE d.PUBLIC", holder);
            engine.execute("BEGIN", holder);
            engine.execute("UPDATE t SET k = 2", holder);
            final String refused = String.valueOf(engine.executeQuery("CALL updating()", session).getRows().get(0)
                .getValue(0));
            assertTrue(refused.contains("waiting for this lock is currently not allowed"), refused);
            engine.execute("COMMIT", holder);
            assertEquals("updated", String.valueOf(engine.executeQuery("CALL updating()", session).getRows().get(0)
                .getValue(0)));
            assertEquals(12L, ((Number) engine.executeQuery("SELECT k FROM t", session).getRows().get(0).getValue(0))
                .longValue());
        } finally {
            engine.shutdown();
        }
    }

    /**
     * A frame a worker thread saves under an unqualified name asks whether the table is there where the session
     * stands, as the statements that write it do: a table of that name where the engine itself stands is another.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aWorkersSaveLooksForItsTableWhereTheSessionStands(final boolean beside) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        // Where a new session stands, and where a thread that is in no session reads an unqualified name.
        properties.setProperty(EngineConfig.PROP_DATABASE_DEFAULT, "landing");
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE TABLE landing.PUBLIC.saved (k INT)", session);
            engine.execute("CREATE DATABASE d", session);
            engine.execute("CREATE SCHEMA d.other", session);
            engine.execute("USE d.PUBLIC", session);
            engine.execute("""
                CREATE PROCEDURE saving() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
                PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' EXECUTE AS CALLER AS $$
                import threading
                def run(session):
                    session.sql('USE SCHEMA d.other').collect()
                    out = []
                    def work():
                        try:
                            session.create_dataframe([[5]], schema=['k']).write.save_as_table('saved')
                            out.append(str(session.sql('SELECT SUM(k) FROM d.other.saved').collect()[0][0]))
                        except BaseException as failed:
                            out.append('failed: ' + str(failed))
                    worker = threading.Thread(target=work)
                    worker.start()
                    worker.join(60)
                    return ','.join(out)
                $$
                """, session);
            assertEquals("5", String.valueOf(engine.executeQuery("CALL saving()", session).getRows().get(0)
                .getValue(0)));
            assertEquals(0L, engine.executeQuery("SELECT * FROM landing.PUBLIC.saved", session).getRowCount());
        } finally {
            engine.shutdown();
        }
    }
}
