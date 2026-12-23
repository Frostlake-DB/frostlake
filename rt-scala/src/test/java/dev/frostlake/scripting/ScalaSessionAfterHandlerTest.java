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
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The session a Scala procedure's handler is handed takes a statement from another thread only while that handler
 * runs, as a Java handler's does: a thread the handler started and joined stores its row, and one that outlives the
 * handler is refused its statement and stores nothing, whether the handler took the Scala API's session or the Java
 * API's, on an engine used alone and behind sessions, in both lock modes.
 */
public class ScalaSessionAfterHandlerTest {

    /** Far beyond any wait of a run that works. */
    private static final long PATIENCE_SECONDS = 300;

    /** Opened by the test once the CALL has returned: the handler's thread sends its statement then. */
    private static volatile CountDownLatch callOver;
    /** Opened by the handler's thread once its statement has been answered or refused. */
    private static volatile CountDownLatch lateDone;
    /** What the handler's thread met: null for a statement that ran. */
    private static final AtomicReference<Throwable> LATE_OUTCOME = new AtomicReference<Throwable>();

    private static final String CLAUSES = " RETURNS VARCHAR LANGUAGE SCALA RUNTIME_VERSION = '2.12' "
        + "PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$ ";

    /** A handler over the given session class that leaves a thread behind, which sends its statement later. */
    private static String lateProcedure(final String name, final String sessionClass) {
        return "CREATE PROCEDURE d.PUBLIC." + name + "()" + CLAUSES + """
            object H {
              def run(s: %s): String = {
                new Thread(new Runnable {
                  def run(): Unit = dev.frostlake.scripting.ScalaSessionAfterHandlerTest.sendLate(new Runnable {
                    def run(): Unit = { s.sql("INSERT INTO d.PUBLIC.t VALUES (1)").collect() }
                  })
                }).start()
                "returned"
              }
            }
            $$""".formatted(sessionClass);
    }

    /** A handler over the given session class that waits for the thread it started. */
    private static String joinedProcedure(final String name, final String sessionClass) {
        return "CREATE PROCEDURE d.PUBLIC." + name + "()" + CLAUSES + """
            object H {
              def run(s: %s): String = {
                val worker = new Thread(new Runnable {
                  def run(): Unit = { s.sql("INSERT INTO d.PUBLIC.t VALUES (7)").collect() }
                })
                worker.start()
                worker.join()
                "joined"
              }
            }
            $$""".formatted(sessionClass);
    }

    /** The handler's thread, after the CALL: the statement it was given. */
    public static void sendLate(final Runnable statement) {
        try {
            if (!callOver.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the CALL has not returned");
            }
            statement.run();
        } catch (final Throwable met) {
            LATE_OUTCOME.set(met);
        } finally {
            lateDone.countDown();
        }
    }

    @BeforeEach
    public void setUp() {
        callOver = new CountDownLatch(1);
        lateDone = new CountDownLatch(1);
        LATE_OUTCOME.set(null);
    }

    @AfterEach
    public void tearDown() {
        callOver.countDown();
    }

    private static EngineConfig config(final boolean parallelWrites) {
        final Properties properties = new Properties();
        if (parallelWrites) {
            properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        }
        return new EngineConfig(properties);
    }

    private static void assertRefusedAsEnded() {
        final Throwable met = LATE_OUTCOME.get();
        assertTrue(met instanceof UnsupportedOperationException, String.valueOf(met));
        assertEquals("The session of a stored procedure cannot be used once the procedure's handler has returned:"
            + " a query was submitted from a thread that outlived it", met.getMessage());
    }

    private void anEngineRefusesAStatementSentAfterTheCall(final boolean parallelWrites, final String sessionClass)
            throws Exception {
        final DatabaseEngine engine = new DatabaseEngine(config(parallelWrites));
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            engine.execute(joinedProcedure("joins_its_thread", sessionClass));
            engine.execute(lateProcedure("leaves_a_thread", sessionClass));
            assertEquals("joined", engine.executeQuery("CALL d.PUBLIC.joins_its_thread()").getRows().get(0)
                .getValues().get(0));
            assertEquals("7", String.valueOf(engine.executeQuery("SELECT SUM(i) FROM d.PUBLIC.t").getRows().get(0)
                .getValues().get(0)));
            assertEquals("returned", engine.executeQuery("CALL d.PUBLIC.leaves_a_thread()").getRows().get(0)
                .getValues().get(0));
            callOver.countDown();
            BoundedWait.await(lateDone);
            assertRefusedAsEnded();
            assertEquals(1, engine.executeQuery("SELECT * FROM d.PUBLIC.t").getRowCount());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void anEngineRefusesAStatementSentAfterTheCall() throws Exception {
        anEngineRefusesAStatementSentAfterTheCall(false, "com.snowflake.snowpark.Session");
    }

    @Test
    public void anEngineRefusesAStatementSentAfterTheCallWhenWritesRunBeside() throws Exception {
        anEngineRefusesAStatementSentAfterTheCall(true, "com.snowflake.snowpark.Session");
    }

    @Test
    public void anEngineRefusesAStatementSentThroughTheJavaSessionAfterTheCall() throws Exception {
        anEngineRefusesAStatementSentAfterTheCall(false, "com.snowflake.snowpark_java.Session");
    }

    private void aRequestsSessionRefusesAStatementSentAfterTheCall(final boolean parallelWrites) throws Exception {
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(config(parallelWrites));
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE DATABASE d", session);
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", session);
            engine.execute(joinedProcedure("joins_its_thread", "com.snowflake.snowpark.Session"), session);
            engine.execute(lateProcedure("leaves_a_thread", "com.snowflake.snowpark.Session"), session);
            assertEquals("joined", engine.executeQuery("CALL d.PUBLIC.joins_its_thread()", session).getRows().get(0)
                .getValues().get(0));
            assertEquals("returned", engine.executeQuery("CALL d.PUBLIC.leaves_a_thread()", session).getRows().get(0)
                .getValues().get(0));
            callOver.countDown();
            BoundedWait.await(lateDone);
            assertRefusedAsEnded();
            final SessionContext other = engine.createSession();
            assertEquals("7", String.valueOf(engine.executeQuery("SELECT SUM(i) FROM d.PUBLIC.t", other).getRows()
                .get(0).getValues().get(0)));
            assertEquals(1, engine.executeQuery("SELECT * FROM d.PUBLIC.t", other).getRowCount());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aRequestsSessionRefusesAStatementSentAfterTheCall() throws Exception {
        aRequestsSessionRefusesAStatementSentAfterTheCall(false);
    }

    @Test
    public void aRequestsSessionRefusesAStatementSentAfterTheCallWhenWritesRunBeside() throws Exception {
        aRequestsSessionRefusesAStatementSentAfterTheCall(true);
    }
}
