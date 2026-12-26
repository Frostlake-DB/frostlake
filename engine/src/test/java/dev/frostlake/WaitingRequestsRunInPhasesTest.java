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
package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.http.SessionContext;
import dev.frostlake.types.StringType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sessions' statements that wait for the engine are given it in phases: the statements that take the engine alone
 * run one after the other, then every query that waits runs together - however they were mixed as they arrived.
 *
 * <p>A query runs and keeps the engine shared; behind it three statements that take the engine alone and four
 * queries arrive, a statement, two queries, a statement, two queries, a statement. Each query calls a function
 * that tells which of the three statements have run by then, and that comes back only once all four queries are
 * in it: they answer if they run together, after the statements. Each case runs with sessions' statements one at
 * a time and computed beside each other.
 *
 * <p>Engine internals - the engine's lock is looked at, a function is registered - so the class is embedded-only.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
public class WaitingRequestsRunInPhasesTest {

    private static final long PATIENCE_MINUTES = 2;
    private static final List<String> WAREHOUSES = Arrays.asList("PHASE_WH_1", "PHASE_WH_2", "PHASE_WH_3");

    private ConcurrentDatabaseEngine concurrent;
    private DatabaseEngine engine;
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
    private final CountDownLatch firstQueryRuns = new CountDownLatch(1);
    private final CountDownLatch firstQueryGoesOn = new CountDownLatch(1);
    private final CountDownLatch together = new CountDownLatch(4);
    /** The queries whose function was called already: a second call of one comes back at once. */
    private final Set<String> called = ConcurrentHashMap.newKeySet();
    /** How many of the three warehouses each waiting query found, read while it shares the engine. */
    private final List<Integer> warehousesFound = Collections.synchronizedList(new ArrayList<Integer>());
    private final List<Thread> threads = new ArrayList<Thread>();
    /** How each statement that was sent with a cancellation token ended. */
    private final Map<String, String> answers = new ConcurrentHashMap<String, String>();

    @AfterEach
    public void tearDown() throws InterruptedException {
        firstQueryGoesOn.countDown();
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        }
        if (concurrent != null) {
            concurrent.shutdown();
        }
    }

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        engine = concurrent.getEngine();
        engine.getFunctionRegistry().register(new BuiltInFunction("FL_PHASE_QUERY", StringType.VARCHAR) {
            @Override
            public Object evaluate(final List<Object> args) {
                final String query = String.valueOf(args.get(0));
                if (!called.add(query)) {
                    return query;
                }
                if ("first".equals(query)) {
                    firstQueryRuns.countDown();
                    await(firstQueryGoesOn);
                    return query;
                }
                int found = 0;
                for (final String warehouse : WAREHOUSES) {
                    if (engine.getCatalog().hasWarehouse(warehouse)) {
                        found++;
                    }
                }
                warehousesFound.add(found);
                // It keeps the engine shared until the other three queries share it too.
                together.countDown();
                await(together);
                return query;
            }

            @Override
            public int getMinArgCount() {
                return 1;
            }

            @Override
            public int getMaxArgCount() {
                return 1;
            }
        });
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertTrue(latch.await(PATIENCE_MINUTES, TimeUnit.MINUTES), "the queries that waited never ran together");
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private Thread statement(final String name, final String sql) {
        return statement(name, sql, null);
    }

    /** A statement of a session of its own; with a token, what it is refused with is kept under its name. */
    private Thread statement(final String name, final String sql, final StatementCancellation token) {
        final SessionContext session = concurrent.createSession();
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    StatementCancellation.offer(token);
                    concurrent.execute(sql, session);
                    answers.put(name, "ran");
                } catch (final RuntimeException refused) {
                    if (token == null) {
                        failure.compareAndSet(null, refused);
                    } else {
                        answers.put(name, String.valueOf(refused.getMessage()));
                    }
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
        thread.setDaemon(true);
        threads.add(thread);
        thread.start();
        return thread;
    }

    /** A query that comes to wait for the next reader phase, at the gate of the engine's lock. */
    private void queryThatWaits(final String name) {
        final Thread query = statement(name, "SELECT FL_PHASE_QUERY('" + name + "')");
        EngineQueueWait.untilQueued(engine, query);
        assertFalse(engine.access().engineLock().hasQueuedThread(query), "a query stands at the gate");
    }

    /** A statement that comes to wait for the engine alone, in the queue of the lock itself. */
    private void statementThatWaitsAlone(final String warehouse) {
        statementThatWaitsAlone(warehouse, null);
    }

    private void statementThatWaitsAlone(final String warehouse, final StatementCancellation token) {
        final EngineLock lock = engine.access().engineLock();
        final Thread statement = statement("create-" + warehouse, "CREATE WAREHOUSE " + warehouse, token);
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(PATIENCE_MINUTES);
        while (!lock.hasQueuedThread(statement)) {
            assertTrue(statement.isAlive(), "the statement ended where it should wait for the engine alone");
            assertTrue(System.nanoTime() < deadline, "the statement never came to wait for the engine alone");
            Thread.yield();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theStatementsThatWaitRunThenEveryQueryThatWaitsRunsTogether(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final EngineLock lock = engine.access().engineLock();
        statement("first", "SELECT FL_PHASE_QUERY('first')");
        await(firstQueryRuns);

        statementThatWaitsAlone(WAREHOUSES.get(0));
        queryThatWaits("query-1");
        queryThatWaits("query-2");
        statementThatWaitsAlone(WAREHOUSES.get(1));
        queryThatWaits("query-3");
        queryThatWaits("query-4");
        statementThatWaitsAlone(WAREHOUSES.get(2));
        assertEquals(4, lock.phases().readersAtGate());
        assertEquals(3, lock.phases().writersPast());
        assertEquals(3, lock.getQueueLength(), "only the statements that take the engine alone are queued for it");
        assertEquals(1, lock.getReadLockCount(), "the first query shares the engine, and no other yet");
        assertTrue(warehousesFound.isEmpty());

        firstQueryGoesOn.countDown();
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
        assertNull(failure.get());
        assertEquals(Arrays.asList(3, 3, 3, 3), warehousesFound,
            "each query that waited ran after all three statements, and all four together");
        assertTrue(lock.waiting().isEmpty());
        assertEquals(0, lock.getReadLockCount());
        assertFalse(lock.isWriteLocked());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementCanceledWhileItWaitsForTheEngineRunsNothingWhenItsTurnComes(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final EngineLock lock = engine.access().engineLock();
        statement("first", "SELECT FL_PHASE_QUERY('first')");
        await(firstQueryRuns);

        // Behind the query that runs: a statement that takes the engine alone, and one more that is canceled
        // while it stands in the lock's queue; a query that is canceled while it stands at the gate.
        final StatementCancellation canceledAlone = new StatementCancellation(0);
        final StatementCancellation canceledQuery = new StatementCancellation(0);
        statementThatWaitsAlone(WAREHOUSES.get(0));
        statementThatWaitsAlone(WAREHOUSES.get(1), canceledAlone);
        final Thread query = statement("canceled-query", "SELECT FL_PHASE_QUERY('canceled-query')", canceledQuery);
        EngineQueueWait.untilQueued(engine, query);
        canceledAlone.cancel();
        canceledQuery.cancel();
        // A cancel takes no lock and moves no thread: both wait on for their turn.
        assertEquals(1, lock.phases().readersAtGate());
        assertEquals(2, lock.phases().writersPast());
        assertEquals(2, lock.getQueueLength());

        firstQueryGoesOn.countDown();
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
        assertNull(failure.get());
        assertEquals("SQL execution canceled", answers.get("create-" + WAREHOUSES.get(1)));
        assertEquals("SQL execution canceled", answers.get("canceled-query"));
        assertTrue(engine.getCatalog().hasWarehouse(WAREHOUSES.get(0)), "the statement that was not canceled ran");
        assertFalse(engine.getCatalog().hasWarehouse(WAREHOUSES.get(1)), "the canceled statement changed nothing");
        assertFalse(called.contains("canceled-query"), "the canceled query read nothing");
        assertTrue(lock.waiting().isEmpty());
        assertFalse(lock.hasQueuedThreads());
        assertEquals(0, lock.phases().writersPast());
        assertEquals(0, lock.phases().readersAtGate());
        assertEquals(0, lock.getReadLockCount());
        assertFalse(lock.isWriteLocked());
    }
}
