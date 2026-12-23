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

package dev.frostlake.http;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for concurrent SQL execution
 */
public class ConcurrentExecutionTest {
    private static final Logger logger = LoggerFactory.getLogger(ConcurrentExecutionTest.class);

    private static volatile CountDownLatch heldEntered = new CountDownLatch(1);
    private static volatile CountDownLatch heldMayEnd = new CountDownLatch(1);

    private ConcurrentDatabaseEngine engine;

    @BeforeEach
    public void setup() {
        engine = new ConcurrentDatabaseEngine();
    }

    @AfterEach
    public void teardown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    @Test
    public void testSingleSession() {
        final SessionContext session = engine.createSession();
        assertNotNull(session.getSessionId());

        // Create database and table
        engine.execute("CREATE DATABASE test_db", session);
        engine.execute("USE DATABASE test_db", session);
        engine.execute("USE SCHEMA PUBLIC", session);
        engine.execute("CREATE TABLE users (id INT, name VARCHAR)", session);
        engine.execute("INSERT INTO users VALUES (1, 'Alice')", session);

        // Query data
        final ResultSet rs = engine.executeQuery("SELECT * FROM users", session);
        assertEquals(1, rs.getRowCount());
        rs.next();
        assertEquals("Alice", rs.getValue("name"));
    }

    @Test
    public void testMultipleSessions() {
        // Create two sessions
        final SessionContext session1 = engine.createSession();
        final SessionContext session2 = engine.createSession();

        assertNotEquals(session1.getSessionId(), session2.getSessionId());

        // Session 1: Create database db1
        engine.execute("CREATE DATABASE db1", session1);
        engine.execute("USE DATABASE db1", session1);
        engine.execute("CREATE TABLE users1 (id INT, name VARCHAR)", session1);
        engine.execute("INSERT INTO users1 VALUES (1, 'Alice')", session1);

        // Session 2: Create database db2
        engine.execute("CREATE DATABASE db2", session2);
        engine.execute("USE DATABASE db2", session2);
        engine.execute("CREATE TABLE users2 (id INT, name VARCHAR)", session2);
        engine.execute("INSERT INTO users2 VALUES (2, 'Bob')", session2);

        // Verify each session sees its own data
        final ResultSet rs1 = engine.executeQuery("SELECT * FROM users1", session1);
        assertEquals(1, rs1.getRowCount());
        rs1.next();
        assertEquals("Alice", rs1.getValue("name"));

        final ResultSet rs2 = engine.executeQuery("SELECT * FROM users2", session2);
        assertEquals(1, rs2.getRowCount());
        rs2.next();
        assertEquals("Bob", rs2.getValue("name"));
    }

    @Test
    public void testConcurrentReads() throws Exception {
        // Setup: Create table with data
        final SessionContext setupSession = engine.createSession();
        engine.execute("CREATE DATABASE test_db", setupSession);
        engine.execute("USE DATABASE test_db", setupSession);
        engine.execute("CREATE TABLE data (id INT, value VARCHAR)", setupSession);

        for (int i = 0; i < 100; i++) {
            engine.execute(String.format(Locale.ROOT, "INSERT INTO data VALUES (%d, 'value%d')", i, i), setupSession);
        }

        // Test: Multiple concurrent reads
        final int numThreads = 10;
        final int readsPerThread = 20;
        final ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        final CountDownLatch latch = new CountDownLatch(numThreads);
        final List<Future<Integer>> futures = new ArrayList<>();

        for (int t = 0; t < numThreads; t++) {
            final Future<Integer> future = executor.submit(new Callable<Integer>() {
                @Override
                public Integer call() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE DATABASE test_db", session);

                    int successCount = 0;
                    for (int i = 0; i < readsPerThread; i++) {
                        try {
                            final ResultSet rs = engine.executeQuery("SELECT * FROM data", session);
                            if (rs.getRowCount() == 100) {
                                successCount++;
                            }
                        } catch (final Exception e) {
                            logger.error("Read error: {}", e.getMessage(), e);
                        }
                    }
                    latch.countDown();
                    return Integer.valueOf(successCount);
                }
            });
            futures.add(future);
        }

        // Wait for completion
        assertTrue(latch.await(30, TimeUnit.SECONDS), "Threads did not complete in time");
        executor.shutdown();

        // Every read answers every row: a reader does not disturb another.
        int totalSuccesses = 0;
        for (final Future<Integer> future : futures) {
            totalSuccesses += future.get();
        }
        assertEquals(numThreads * readsPerThread, totalSuccesses);
    }

    @Test
    public void testConcurrentWrites() throws Exception {
        // Setup: Create database and table
        final SessionContext setupSession = engine.createSession();
        engine.execute("CREATE DATABASE test_db", setupSession);
        engine.execute("USE DATABASE test_db", setupSession);
        engine.execute("CREATE TABLE counters (id INT, count INT)", setupSession);
        engine.execute("INSERT INTO counters VALUES (1, 0)", setupSession);

        // Test: Multiple concurrent writes
        final int numThreads = 5;
        final int writesPerThread = 10;
        final ExecutorService executor = Executors.newFixedThreadPool(numThreads);
        final CountDownLatch latch = new CountDownLatch(numThreads);

        for (int t = 0; t < numThreads; t++) {
            final int threadId = t;
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE DATABASE test_db", session);

                    for (int i = 0; i < writesPerThread; i++) {
                        try {
                            engine.execute(
                                String.format(Locale.ROOT, "INSERT INTO counters VALUES (%d, %d)", threadId * 100 + i,
                                    i),
                                session
                            );
                        } catch (final Exception e) {
                            logger.error("Write error: {}", e.getMessage(), e);
                        }
                    }
                    latch.countDown();
                }
            });
        }

        // Wait for completion
        assertTrue(latch.await(30, TimeUnit.SECONDS), "Threads did not complete in time");
        executor.shutdown();

        // Verify total row count
        final ResultSet rs = engine.executeQuery("SELECT * FROM counters", setupSession);
        assertEquals(1 + (numThreads * writesPerThread), rs.getRowCount(),
            "All concurrent writes should be committed");
    }

    @Test
    public void testSessionIsolation() {
        final SessionContext session1 = engine.createSession();
        final SessionContext session2 = engine.createSession();

        // Session 1: Create database and use it
        engine.execute("CREATE DATABASE db1", session1);
        engine.execute("USE DATABASE db1", session1);

        // Session 2: still has no current database
        assertEquals(null, session2.getCurrentDatabase());

        // Session 2: Create different database
        engine.execute("CREATE DATABASE db2", session2);
        engine.execute("USE DATABASE db2", session2);

        // Verify isolation (database names are stored uppercase)
        assertEquals("DB1", session1.getCurrentDatabase());
        assertEquals("DB2", session2.getCurrentDatabase());
    }

    @Test
    public void testSessionTimeout() throws InterruptedException {
        final SessionManager manager = new SessionManager(1000);

        final SessionContext session = manager.createSession();
        final String sessionId = session.getSessionId();

        assertNotNull(manager.getSession(sessionId));
        // A session just used is not idle past a timeout far longer than the test.
        assertFalse(session.isExpired(60_000));

        // Once it has been idle longer than a timeout, it is expired by it.
        Thread.sleep(50);
        assertTrue(session.isExpired(10));
    }

    @Test
    public void testActiveSessionCount() {
        assertEquals(0, engine.getActiveSessionCount());

        final SessionContext s1 = engine.createSession();
        assertEquals(1, engine.getActiveSessionCount());

        final SessionContext s2 = engine.createSession();
        assertEquals(2, engine.getActiveSessionCount());

        engine.removeSession(s1.getSessionId());
        assertEquals(1, engine.getActiveSessionCount());

        engine.removeSession(s2.getSessionId());
        assertEquals(0, engine.getActiveSessionCount());
    }

    /**
     * A query holds the engine's shared lock for as long as it runs, and other sessions' queries run to their end
     * meanwhile, inside the engine, while a statement that changes the catalog waits for it. The held query calls a
     * function that returns when the test lets it: a wait in SYSTEM$WAIT would not do, since a query sleeps that
     * with the lock given up.
     */
    @Test
    public void testReadWriteLocking() throws Exception {
        heldEntered = new CountDownLatch(1);
        heldMayEnd = new CountDownLatch(1);
        final SessionContext setupSession = engine.createSession();
        engine.execute("CREATE DATABASE test_db", setupSession);
        engine.execute("USE DATABASE test_db", setupSession);
        engine.execute("CREATE TABLE test (id INT)", setupSession);
        engine.execute("INSERT INTO test VALUES (1), (2), (3)", setupSession);
        engine.execute("""
            CREATE FUNCTION held_until_let(n INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'Held.until' AS $$
            class Held {
                public static int until(int n) throws Exception {
                    return dev.frostlake.http.ConcurrentExecutionTest.heldUntilLet(n);
                }
            }
            $$""", setupSession);

        final SessionContext holder = engine.createSession();
        engine.execute("USE DATABASE test_db", holder);

        final ExecutorService executor = Executors.newFixedThreadPool(6);
        try {
            final Future<ResultSet> held = executor.submit(new Callable<ResultSet>() {
                @Override
                public ResultSet call() {
                    return engine.executeQuery("SELECT held_until_let(COUNT(*)::INT) AS n FROM test", holder);
                }
            });
            assertTrue(heldEntered.await(20, TimeUnit.SECONDS), "the held query never called its function");

            // Each reader runs to its end while the held query still holds the shared lock.
            final List<Future<String>> readers = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                readers.add(executor.submit(new Callable<String>() {
                    @Override
                    public String call() {
                        final SessionContext session = engine.createSession();
                        engine.execute("USE DATABASE test_db", session);
                        final ResultSet rs = engine.executeQuery("SELECT COUNT(*) AS n FROM test", session);
                        rs.next();
                        return String.valueOf(rs.getValue("N"));
                    }
                }));
            }
            for (final Future<String> reader : readers) {
                assertEquals("3", reader.get(20, TimeUnit.SECONDS), "a reader waited for the held query");
            }
            assertFalse(held.isDone(), "the held query ended before the readers did");

            // A writer of the catalog waits for the held query: the lock the readers shared is no writer's meanwhile.
            final Future<ExecutionResult> writer = executor.submit(new Callable<ExecutionResult>() {
                @Override
                public ExecutionResult call() {
                    final SessionContext session = engine.createSession();
                    engine.execute("USE DATABASE test_db", session);
                    return engine.execute("ALTER TABLE test ADD COLUMN note VARCHAR", session);
                }
            });
            assertThrows(TimeoutException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    writer.get(500, TimeUnit.MILLISECONDS);
                }
            }, "a writer ran beside the held query");
            assertFalse(held.isDone(), "the held query ended before it was let");

            heldMayEnd.countDown();
            final ResultSet heldRows = held.get(20, TimeUnit.SECONDS);
            assertTrue(heldRows.next());
            assertEquals("3", String.valueOf(heldRows.getValue(0)));

            final ExecutionResult written = writer.get(20, TimeUnit.SECONDS);
            assertTrue(written.isSuccess(), written.getErrorMessage());
            assertEquals(2, engine.executeQuery("SELECT * FROM test", setupSession).getColumnCount());
        } finally {
            heldMayEnd.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "a statement of the test kept running");
        }
    }

    /**
     * What the held query's function does: says that the query runs, and returns once the test lets it.
     *
     * @param n its argument
     * @return the argument
     * @throws InterruptedException when the thread is interrupted
     */
    public static int heldUntilLet(final int n) throws InterruptedException {
        heldEntered.countDown();
        heldMayEnd.await(60, TimeUnit.SECONDS);
        return n;
    }
}
