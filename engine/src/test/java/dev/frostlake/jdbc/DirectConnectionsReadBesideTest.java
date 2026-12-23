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
package dev.frostlake.jdbc;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * In-process connections to one engine run their queries beside each other, and beside the queries of a wrapper's
 * sessions over the same engine: a query of one connection stops inside a function it calls, and another
 * connection's query, or a session's, is answered meanwhile.
 */
public class DirectConnectionsReadBesideTest {

    private static final long PATIENCE_SECONDS = 5;

    private static volatile CountDownLatch entered;
    private static volatile CountDownLatch released;
    private static volatile boolean answered;
    private static volatile boolean answeredWhileStopped;

    private DatabaseEngine engine;
    private DirectConnection first;
    private DirectConnection second;

    /** What the first connection's query calls: it stops until the other query is answered, or patience ends. */
    public static int stop(final int value) {
        entered.countDown();
        try {
            released.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        answeredWhileStopped = answered;
        return value;
    }

    @BeforeEach
    public void setUp() throws SQLException {
        engine = new DatabaseEngine();
        first = new DirectConnection(engine);
        second = new DirectConnection(engine);
        entered = new CountDownLatch(1);
        released = new CountDownLatch(1);
        answered = false;
        answeredWhileStopped = false;
        try (Statement statement = first.createStatement()) {
            statement.execute("CREATE DATABASE d");
            statement.execute("USE d.PUBLIC");
            statement.execute("CREATE TABLE t (k INT)");
            statement.execute("INSERT INTO t VALUES (1), (2)");
            statement.execute("CREATE FUNCTION stop(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'S.f' AS $$ "
                + "class S { "
                + "public static int f(int x) { return dev.frostlake.jdbc.DirectConnectionsReadBesideTest.stop(x); } "
                + "} $$");
        }
    }

    @AfterEach
    public void tearDown() throws SQLException {
        first.close();
        second.close();
        engine.shutdown();
    }

    /** Starts the first connection's query on a thread of its own and waits until it has stopped in its function. */
    private Thread stoppedQuery(final Throwable[] failure) throws InterruptedException {
        final Thread running = new Thread(new Runnable() {
            @Override
            public void run() {
                try (Statement statement = first.createStatement();
                     ResultSet rows = statement.executeQuery("SELECT stop(1)")) {
                    rows.next();
                } catch (final SQLException | RuntimeException failed) {
                    failure[0] = failed;
                }
            }
        });
        running.start();
        assertTrue(entered.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "the first query reached its function");
        return running;
    }

    @Test
    public void aQueryOfAnotherConnectionIsAnsweredMeanwhile() throws SQLException, InterruptedException {
        final Throwable[] failure = new Throwable[1];
        final Thread running = stoppedQuery(failure);
        try (Statement statement = second.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t")) {
            rows.next();
            assertEquals(2L, rows.getLong(1));
        }
        answered = true;
        released.countDown();
        BoundedWait.join(running);
        assertNull(failure[0]);
        assertTrue(answeredWhileStopped, "the second connection's query waited for the first one's");
    }

    @Test
    public void aQueryOfAWrappersSessionIsAnsweredMeanwhile() throws InterruptedException {
        final ConcurrentDatabaseEngine sessions = ConcurrentDatabaseEngine.sharing(engine);
        try {
            final SessionContext session = sessions.createSession();
            final Throwable[] failure = new Throwable[1];
            final Thread running = stoppedQuery(failure);
            assertEquals(2L, ((Number) sessions.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t", session).getRows()
                .get(0).getValues().get(0)).longValue());
            answered = true;
            released.countDown();
            BoundedWait.join(running);
            assertNull(failure[0]);
            assertTrue(answeredWhileStopped, "the session's query waited for the connection's");
        } finally {
            sessions.shutdown();
        }
    }
}
