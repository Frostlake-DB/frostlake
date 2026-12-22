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

import dev.frostlake.executor.CatalogReadings;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.transaction.StaleComputation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A statement that holds one database alone sharing the data: statements in other databases run beside it, and it
 * waits for nothing once it holds its database - what another request holds is refused, and it runs again holding
 * all of the data.
 */
public class DatabaseHeldSharingDataTest {

    private static final long PATIENCE_SECONDS = 10;

    private ReentrantReadWriteLock engineLock;
    private ReentrantReadWriteLock allData;
    private EngineDataLock data;
    private ConcurrentHashMap<String, ReentrantReadWriteLock> databaseLocks;
    private CatalogReadings readings;

    @BeforeEach
    public void setUp() {
        engineLock = new ReentrantReadWriteLock();
        allData = new ReentrantReadWriteLock();
        data = new EngineDataLock(allData, true);
        databaseLocks = new ConcurrentHashMap<String, ReentrantReadWriteLock>();
        readings = new CatalogReadings(engineLock);
    }

    /** The holds of a request of its own, begun reading as a front end begins one: the engine and the data shared. */
    private EngineDatabaseHolds holds() {
        return new EngineDatabaseHolds(engineLock, data, databaseLocks);
    }

    private EngineScriptedLocks begun(final EngineDatabaseHolds holds) {
        engineLock.readLock().lock();
        data.share();
        return new EngineScriptedLocks(engineLock, data, readings, holds);
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits, for up to {@link #PATIENCE_SECONDS}, until the thread waits for the lock, or fails saying so. */
    private static void awaitQueued(final ReentrantReadWriteLock lock, final Thread thread, final String never)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (!lock.hasQueuedThread(thread)) {
            if (System.nanoTime() > deadline) {
                fail(never);
            }
            Thread.sleep(1);
        }
    }

    private Thread holding(final String database, final CountDownLatch held, final CountDownLatch end,
                           final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final EngineScriptedLocks locks = begun(holds());
                    locks.aloneInDatabaseSharingData(database);
                    held.countDown();
                    await(end);
                    locks.release();
                } catch (final Throwable t) {
                    failed.compareAndSet(null, t);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    @Test
    public void twoStatementsThatEachHoldADatabaseRunAtOnce() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(2);
        final CountDownLatch end = new CountDownLatch(1);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread first = holding("d1", held, end, failed);
        final Thread second = holding("d2", held, end, failed);
        assertTrue(held.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "both hold their database at once");
        assertEquals(2, allData.getReadLockCount(), "each shares the data");
        assertTrue(databaseLocks.get("D1").isWriteLocked());
        assertTrue(databaseLocks.get("D2").isWriteLocked());
        end.countDown();
        first.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        second.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertEquals(0, allData.getReadLockCount());
        assertFalse(databaseLocks.get("D1").isWriteLocked());
    }

    @Test
    public void aStatementTakesItsDatabasePastOneThatWaitsForAllOfTheData() throws InterruptedException {
        // A request reads holding the data still; a statement waits to take all of it alone.
        final CountDownLatch begun = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread local = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final EngineScriptedLocks locks = begun(holds());
                    begun.countDown();
                    await(go);
                    locks.aloneInDatabaseSharingData("d1");
                    held.countDown();
                    await(end);
                    locks.release();
                } catch (final Throwable t) {
                    failed.compareAndSet(null, t);
                }
            }
        });
        local.setDaemon(true);
        local.start();
        assertTrue(begun.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        data.share();
        final Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                data.takeAll();
                data.releaseAll();
            }
        });
        writer.setDaemon(true);
        writer.start();
        awaitQueued(allData, writer, "the writer never waited for all of the data");
        // Waiting behind that statement, holding its database, it would wait for every request that shares the data:
        // one of them may wait for the database. It shares the data past it.
        go.countDown();
        assertTrue(held.await(PATIENCE_SECONDS, TimeUnit.SECONDS), "it took its database past the waiting statement");
        end.countDown();
        local.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        data.unshare();
        writer.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(writer.isAlive());
        assertNull(failed.get(), String.valueOf(failed.get()));
    }

    @Test
    public void aStatementThatMeetsADatabaseHeldElsewhereRunsAgainHoldingAllOfTheData() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread other = holding("d2", held, end, failed);
        assertTrue(held.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        final AtomicBoolean ranAgain = new AtomicBoolean();
        final CountDownLatch refused = new CountDownLatch(1);
        final Thread local = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final EngineDatabaseHolds holds = holds();
                    final EngineScriptedLocks locks = begun(holds);
                    locks.aloneInDatabaseSharingData("d1");
                    refused.countDown();
                    try {
                        holds.reading("d2");
                    } catch (final StaleComputation stale) {
                        ranAgain.set(data.holdsAll() && "D1".equals(holds.alone()) && !locks.sharesDataInDatabase());
                    }
                    locks.release();
                } catch (final Throwable t) {
                    failed.compareAndSet(null, t);
                }
            }
        });
        local.setDaemon(true);
        local.start();
        assertTrue(refused.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        // It runs again once the other statement lets the data go, holding its database and all of the data.
        awaitQueued(allData, local, "it never waited for all of the data");
        assertFalse(databaseLocks.get("D1").isWriteLocked(), "and not its database meanwhile");
        end.countDown();
        local.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        other.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertTrue(ranAgain.get(), "it held its database and all of the data alone to run again");
    }

    @Test
    public void twoStatementsThatReachIntoEachOthersDatabaseBothEnd() throws InterruptedException {
        for (int round = 0; round < 200; round++) {
            final CountDownLatch held = new CountDownLatch(2);
            final AtomicInteger stale = new AtomicInteger();
            final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
            final Thread first = reaching("d1", "d2", held, stale, failed);
            final Thread second = reaching("d2", "d1", held, stale, failed);
            first.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            second.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            assertFalse(first.isAlive() || second.isAlive(), "neither waits for the other for good, round " + round);
            assertNull(failed.get(), String.valueOf(failed.get()));
            assertTrue(stale.get() >= 1, "at least one met the other's database held");
            assertEquals(0, allData.getReadLockCount());
            assertFalse(allData.isWriteLocked());
        }
    }

    private Thread reaching(final String own, final String other, final CountDownLatch held,
                            final AtomicInteger stale, final AtomicReference<Throwable> failed) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final EngineDatabaseHolds holds = holds();
                    final EngineScriptedLocks locks = begun(holds);
                    locks.aloneInDatabaseSharingData(own);
                    held.countDown();
                    await(held);
                    try {
                        holds.reading(other);
                    } catch (final StaleComputation refused) {
                        stale.incrementAndGet();
                        // Run again, holding all of the data: it reads the other database without waiting for it.
                        holds.reading(other);
                    }
                    locks.release();
                } catch (final Throwable t) {
                    failed.compareAndSet(null, t);
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    @Test
    public void aStatementThatMeetsRowsHeldElsewhereRunsAgainHoldingAllOfTheData() throws InterruptedException {
        final ReentrantReadWriteLock rows = new ReentrantReadWriteLock();
        final RowsLocked table = new RowsLocked() {
            @Override
            public ReentrantReadWriteLock rowsLock() {
                return rows;
            }
        };
        final CountDownLatch taken = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final Thread writer = new Thread(new Runnable() {
            @Override
            public void run() {
                rows.writeLock().lock();
                taken.countDown();
                await(end);
                rows.writeLock().unlock();
            }
        });
        writer.setDaemon(true);
        writer.start();
        assertTrue(taken.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        final EngineDatabaseHolds holds = holds();
        final EngineScriptedLocks locks = begun(holds);
        locks.aloneInDatabaseSharingData("d1");
        assertThrows(StaleComputation.class, new Executable() {
            @Override
            public void execute() {
                data.readingRows(table);
            }
        });
        assertTrue(data.holdsAll(), "it runs again holding all of the data");
        assertTrue(databaseLocks.get("D1").isWriteLockedByCurrentThread());
        locks.release();
        end.countDown();
        writer.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
    }

    @Test
    public void aStatementThatAppliesMoreThanItsDatabaseRunsAgainHoldingAllOfTheData() {
        final EngineDatabaseHolds holds = holds();
        final EngineScriptedLocks locks = begun(holds);
        locks.aloneInDatabaseSharingData("d1");
        assertTrue(locks.sharesDataInDatabase());
        assertThrows(StaleComputation.class, new Executable() {
            @Override
            public void execute() {
                locks.apply();
            }
        });
        assertTrue(data.holdsAll());
        assertFalse(locks.sharesDataInDatabase());
        // Running again, it applies holding all of it.
        locks.apply();
        locks.release();
        assertFalse(allData.isWriteLocked());
        assertEquals(0, allData.getReadLockCount());
        assertFalse(databaseLocks.get("D1").isWriteLocked());
    }
}
