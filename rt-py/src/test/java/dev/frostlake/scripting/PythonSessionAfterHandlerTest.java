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
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.udf.HandlerCall;
import dev.frostlake.http.SessionContext;
import dev.frostlake.rt.py.SnowparkSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The session handed to a Python procedure's handler takes a statement from a thread the handler started only while
 * the handler runs: one sent after the handler has returned is refused, where it would run beside other sessions'
 * statements with nothing held.
 */
public class PythonSessionAfterHandlerTest {

    private static final String REFUSAL = "Error executing SQL: The session of a stored procedure cannot be used once"
        + " the procedure's handler has returned: a query was submitted from a thread that outlived it";

    @Test
    public void aSessionWhoseHandlersRunHasEndedRefusesAnotherThreadsStatement() throws InterruptedException {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.PUBLIC.t (k INT)");
            final HandlerCall call = HandlerCall.begin();
            final SnowparkSession session;
            try {
                session = new SnowparkSession(engine, false);
                session.sql("INSERT INTO d.PUBLIC.t VALUES (1)");
            } finally {
                call.end();
            }
            final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
            final Thread late = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        session.sql("INSERT INTO d.PUBLIC.t VALUES (2)");
                    } catch (final Throwable refused) {
                        met.set(refused);
                    }
                }
            }, "late");
            late.start();
            BoundedWait.join(late);
            assertNotNull(met.get(), "the statement is refused");
            assertEquals(REFUSAL, met.get().getMessage());
            assertEquals(1, engine.executeQuery("SELECT * FROM d.PUBLIC.t").getRowCount());
        } finally {
            engine.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aThreadThatOutlivesItsHandlerIsRefusedItsStatement(final boolean beside) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE DATABASE d", session);
            engine.execute("USE d.PUBLIC", session);
            engine.execute("CREATE TABLE t (k INT)", session);
            // The thread waits for an event only a later CALL sets, so its statement is sent after this CALL.
            engine.execute("""
                CREATE PROCEDURE leaves_a_thread() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
                PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' EXECUTE AS CALLER AS $$
                import threading
                def run(session):
                    threading.fl_go = threading.Event()
                    threading.fl_out = []
                    def work():
                        threading.fl_go.wait(300)
                        try:
                            session.sql('INSERT INTO d.public.t VALUES (1)').collect()
                            threading.fl_out.append('inserted')
                        except BaseException as failed:
                            threading.fl_out.append(str(failed))
                    threading.fl_worker = threading.Thread(target=work)
                    threading.fl_worker.start()
                    return 'returned'
                $$
                """, session);
            engine.execute("""
                CREATE PROCEDURE lets_it_go() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
                PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' EXECUTE AS CALLER AS $$
                import threading
                def run(session):
                    threading.fl_go.set()
                    threading.fl_worker.join(300)
                    return ','.join(threading.fl_out)
                $$
                """, session);
            assertEquals("returned", String.valueOf(engine.executeQuery("CALL leaves_a_thread()", session).getRows()
                .get(0).getValues().get(0)));
            final String met = String.valueOf(engine.executeQuery("CALL lets_it_go()", session).getRows().get(0)
                .getValues().get(0));
            assertEquals("(1304): null: 100351 (P0000): The session of a stored procedure cannot be used once the"
                + " procedure's handler has returned: a query was submitted from a thread that outlived it", met);
            assertEquals(0, engine.executeQuery("SELECT * FROM t", session).getRowCount());
        } finally {
            engine.shutdown();
        }
    }
}
