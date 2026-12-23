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

import com.snowflake.snowpark_java.Session;
import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.udf.HandlerCall;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * How long the session handed to a stored procedure's handler takes statements from a thread the handler started.
 * While the handler runs, the CALL's statement holds the engine for such a statement. Once the handler has returned
 * it does not: a statement sent then is refused, and one under way as the handler returns is waited for before the
 * CALL goes on, so none runs beside other sessions' statements with nothing held.
 */
public class SnowparkSessionLifetimeTest {

    /** Far beyond any wait of a run that works. */
    private static final long PATIENCE_SECONDS = 300;

    /** Opened by the test once the CALL has returned: the handler's thread sends its statement then. */
    private static volatile CountDownLatch callOver;
    /** Opened by the handler's thread once its statement has been answered or refused. */
    private static volatile CountDownLatch lateDone;
    /** Opened by the function a statement under way calls, which then waits for {@link #release}. */
    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;
    /** What the handler's thread met: null for a statement that ran. */
    private static final AtomicReference<Throwable> LATE_OUTCOME = new AtomicReference<Throwable>();
    /** Which came first: the statement under way going on past its held function, or the CALL returning. */
    private static final AtomicReference<String> ORDER = new AtomicReference<String>();

    private static final String LATE_PROCEDURE = """
        CREATE PROCEDURE d.PUBLIC.leaves_a_thread() RETURNS VARCHAR LANGUAGE JAVA
        PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$
        class H {
            public static String run(final com.snowflake.snowpark_java.Session session) {
                new Thread(new Runnable() {
                    public void run() {
                        dev.frostlake.scripting.SnowparkSessionLifetimeTest.sendLate(session);
                    }
                }).start();
                return "returned";
            }
        }
        $$""";

    private static final String BESIDE_PROCEDURE = """
        CREATE PROCEDURE d.PUBLIC.returns_beside() RETURNS VARCHAR LANGUAGE JAVA
        PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$
        class H {
            public static String run(final com.snowflake.snowpark_java.Session session) throws Exception {
                new Thread(new Runnable() {
                    public void run() {
                        dev.frostlake.scripting.SnowparkSessionLifetimeTest.sendHeld(session);
                    }
                }).start();
                dev.frostlake.scripting.SnowparkSessionLifetimeTest.awaitReached();
                return "returned";
            }
        }
        $$""";

    private static final String JOINED_PROCEDURE = """
        CREATE PROCEDURE d.PUBLIC.joins_its_thread() RETURNS VARCHAR LANGUAGE JAVA
        PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$
        class H {
            public static String run(final com.snowflake.snowpark_java.Session session) throws Exception {
                final Thread worker = new Thread(new Runnable() {
                    public void run() {
                        session.sql("INSERT INTO d.PUBLIC.t VALUES (7)").collect();
                    }
                });
                worker.start();
                worker.join();
                return "joined";
            }
        }
        $$""";

    private static final String HOLD_FUNCTION = """
        CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'F.f' AS $$
        class F {
            public static int f(int x) throws Exception {
                return dev.frostlake.scripting.SnowparkSessionLifetimeTest.hold(x);
            }
        }
        $$""";

    /** The handler's thread, after the CALL: one statement through the session it was handed. */
    public static void sendLate(final Session session) {
        try {
            if (!callOver.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the CALL has not returned");
            }
            session.sql("INSERT INTO d.PUBLIC.t VALUES (1)").collect();
        } catch (final Throwable met) {
            LATE_OUTCOME.set(met);
        } finally {
            lateDone.countDown();
        }
    }

    /** The handler's thread, beside the handler: a statement that is held in the middle. */
    public static void sendHeld(final Session session) {
        try {
            session.sql("INSERT INTO d.PUBLIC.t SELECT d.PUBLIC.hold(2)").collect();
        } catch (final Throwable met) {
            LATE_OUTCOME.set(met);
        } finally {
            lateDone.countDown();
        }
    }

    public static void awaitReached() throws InterruptedException {
        if (!reached.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the thread's statement has not begun");
        }
    }

    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        if (!release.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the statement was not released");
        }
        // Still inside the statement: a CALL that returns only after the statement finds this set.
        ORDER.compareAndSet(null, "statement first");
        return value;
    }

    @BeforeEach
    public void setUp() {
        callOver = new CountDownLatch(1);
        lateDone = new CountDownLatch(1);
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        LATE_OUTCOME.set(null);
        ORDER.set(null);
    }

    @AfterEach
    public void tearDown() {
        callOver.countDown();
        release.countDown();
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

    /**
     * Waits until the thread running the CALL waits for the statement its handler left under way, and fails when
     * the CALL returns instead.
     */
    private static void awaitCallWaitingForItsStatement(final Thread call) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (System.nanoTime() < deadline) {
            if (!call.isAlive()) {
                fail("The CALL returned while a statement its handler's thread sent was under way");
            }
            if (call.getState() == Thread.State.WAITING) {
                for (final StackTraceElement frame : call.getStackTrace()) {
                    if (HandlerCall.class.getName().equals(frame.getClassName())
                            && "end".equals(frame.getMethodName())) {
                        return;
                    }
                }
            }
            Thread.onSpinWait();
        }
        fail("The CALL neither returned nor waited for its handler's statement");
    }

    private void anEngineRefusesAStatementSentAfterTheCall(final boolean parallelWrites) throws Exception {
        final DatabaseEngine engine = new DatabaseEngine(config(parallelWrites));
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            engine.execute(LATE_PROCEDURE);
            assertEquals("returned", engine.executeQuery("CALL d.PUBLIC.leaves_a_thread()").getRows().get(0)
                .getValues().get(0));
            callOver.countDown();
            BoundedWait.await(lateDone);
            assertRefusedAsEnded();
            assertEquals(0, engine.executeQuery("SELECT * FROM d.PUBLIC.t").getRowCount());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void anEngineRefusesAStatementSentAfterTheCall() throws Exception {
        anEngineRefusesAStatementSentAfterTheCall(false);
    }

    @Test
    public void anEngineRefusesAStatementSentAfterTheCallWhenWritesRunBeside() throws Exception {
        anEngineRefusesAStatementSentAfterTheCall(true);
    }

    private void aRequestsSessionRefusesAStatementSentAfterTheCall(final boolean parallelWrites) throws Exception {
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(config(parallelWrites));
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE DATABASE d", session);
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", session);
            engine.execute(LATE_PROCEDURE, session);
            assertEquals("returned", engine.executeQuery("CALL d.PUBLIC.leaves_a_thread()", session).getRows().get(0)
                .getValues().get(0));
            callOver.countDown();
            BoundedWait.await(lateDone);
            assertRefusedAsEnded();
            assertEquals(0, engine.executeQuery("SELECT * FROM d.PUBLIC.t", engine.createSession()).getRowCount());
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

    @Test
    public void aConnectionsSessionRefusesAStatementSentAfterTheCall() throws Exception {
        Class.forName("dev.frostlake.jdbc.DatabaseDriver");
        final String url = "jdbc:frostlake:direct:lifetime_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(url);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE d");
            statement.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            statement.execute(LATE_PROCEDURE);
            try (ResultSet answer = statement.executeQuery("CALL d.PUBLIC.leaves_a_thread()")) {
                assertTrue(answer.next());
                assertEquals("returned", answer.getString(1));
            }
            callOver.countDown();
            BoundedWait.await(lateDone);
            assertRefusedAsEnded();
            try (Connection other = DriverManager.getConnection(url);
                 Statement count = other.createStatement();
                 ResultSet rows = count.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    private void theCallWaitsForAStatementUnderWayAsItsHandlerReturns(final boolean parallelWrites)
            throws Exception {
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(config(parallelWrites));
        try {
            final SessionContext session = engine.createSession();
            engine.execute("CREATE DATABASE d", session);
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", session);
            engine.execute(HOLD_FUNCTION, session);
            engine.execute(BESIDE_PROCEDURE, session);
            final AtomicReference<Object> answer = new AtomicReference<Object>();
            final Thread call = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        answer.set(engine.executeQuery("CALL d.PUBLIC.returns_beside()", session).getRows().get(0)
                            .getValues().get(0));
                    } catch (final Throwable met) {
                        answer.set(met);
                    }
                    ORDER.compareAndSet(null, "call first");
                }
            }, "caller");
            call.start();
            BoundedWait.await(reached);
            awaitCallWaitingForItsStatement(call);
            assertFalse(lateDone.getCount() == 0, "the statement is still under way");
            release.countDown();
            BoundedWait.join(call);
            BoundedWait.await(lateDone);
            assertNull(LATE_OUTCOME.get(), String.valueOf(LATE_OUTCOME.get()));
            assertEquals("returned", answer.get());
            assertEquals("statement first", ORDER.get());
            assertEquals(Integer.valueOf(2), Integer.valueOf(((Number) engine.executeQuery(
                "SELECT SUM(i) FROM d.PUBLIC.t", engine.createSession()).getRows().get(0).getValues().get(0))
                .intValue()));
        } finally {
            release.countDown();
            engine.shutdown();
        }
    }

    @Test
    public void theCallWaitsForAStatementUnderWayAsItsHandlerReturns() throws Exception {
        theCallWaitsForAStatementUnderWayAsItsHandlerReturns(false);
    }

    @Test
    public void theCallWaitsForAStatementUnderWayAsItsHandlerReturnsWhenWritesRunBeside() throws Exception {
        theCallWaitsForAStatementUnderWayAsItsHandlerReturns(true);
    }

    @Test
    public void aThreadTheHandlerWaitsForStillSendsItsStatement() {
        final DatabaseEngine engine = new DatabaseEngine(config(false));
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            engine.execute(JOINED_PROCEDURE);
            assertEquals("joined", engine.executeQuery("CALL d.PUBLIC.joins_its_thread()").getRows().get(0)
                .getValues().get(0));
            assertEquals(7, ((Number) engine.executeQuery("SELECT SUM(i) FROM d.PUBLIC.t").getRows().get(0)
                .getValues().get(0)).intValue());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aHandlerThatCallsAnotherProcedureKeepsItsOwnSessionOpenAfterIt() {
        final DatabaseEngine engine = new DatabaseEngine(config(false));
        try {
            engine.execute("CREATE DATABASE d");
            engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            engine.execute(JOINED_PROCEDURE);
            engine.execute("""
                CREATE PROCEDURE d.PUBLIC.calls_then_lends() RETURNS VARCHAR LANGUAGE JAVA
                PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$
                class H {
                    public static String run(final com.snowflake.snowpark_java.Session session) throws Exception {
                        session.sql("CALL d.PUBLIC.joins_its_thread()").collect();
                        final Thread worker = new Thread(new Runnable() {
                            public void run() {
                                session.sql("INSERT INTO d.PUBLIC.t VALUES (100)").collect();
                            }
                        });
                        worker.start();
                        worker.join();
                        return "outer";
                    }
                }
                $$""");
            assertEquals("outer", engine.executeQuery("CALL d.PUBLIC.calls_then_lends()").getRows().get(0)
                .getValues().get(0));
            assertEquals(107, ((Number) engine.executeQuery("SELECT SUM(i) FROM d.PUBLIC.t").getRows().get(0)
                .getValues().get(0)).intValue());
        } finally {
            engine.shutdown();
        }
    }
}
