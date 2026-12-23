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
import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.metastore.model.Database;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * What a request holds of the engine's locks for a statement that changes one database alone: the engine shared,
 * that database alone and the data alone - and what it shares of the databases it reads otherwise.
 */
public class EngineDatabaseLocksTest {

    private ReentrantReadWriteLock engineLock;
    private ReentrantReadWriteLock dataLock;
    private ConcurrentHashMap<String, ReentrantReadWriteLock> databaseLocks;
    private EngineDatabaseHolds databases;
    private EngineScriptedLocks locks;

    @BeforeEach
    public void setUp() {
        engineLock = new ReentrantReadWriteLock();
        dataLock = new ReentrantReadWriteLock();
        final EngineDataLock data = new EngineDataLock(dataLock, false);
        databaseLocks = new ConcurrentHashMap<String, ReentrantReadWriteLock>();
        databases = new EngineDatabaseHolds(engineLock, data, databaseLocks);
        locks = new EngineScriptedLocks(engineLock, data, new CatalogReadings(engineLock), databases);
        // A request begins reading: its front end took the engine and the data shared.
        engineLock.readLock().lock();
        dataLock.readLock().lock();
    }

    private ReentrantReadWriteLock lockOf(final String database) {
        return databaseLocks.get(database);
    }

    /**
     * Waits, for up to ten seconds, until the thread is parked between two tries before it has gone on, or fails
     * saying so.
     */
    private static void awaitParked(final Thread thread, final CountDownLatch goneOn, final String never)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.TIMED_WAITING || goneOn.getCount() == 0) {
            if (System.nanoTime() > deadline || goneOn.getCount() == 0) {
                fail(never);
            }
            Thread.sleep(1);
        }
    }

    /** Waits, for up to ten seconds, until the thread waits for the lock, or fails saying so. */
    private static void awaitQueued(final ReentrantReadWriteLock lock, final Thread thread, final String never)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!lock.hasQueuedThread(thread)) {
            if (System.nanoTime() > deadline) {
                fail(never);
            }
            Thread.sleep(1);
        }
    }

    @Test
    public void aRestingRequestSharesTheDatabasesItReads() {
        locks.rest();
        databases.reading("d1");
        databases.reading("D1");
        databases.reading("d2");
        assertEquals(1, lockOf("D1").getReadHoldCount(), "one hold however the name is spelled");
        assertEquals(1, lockOf("D2").getReadHoldCount());
        locks.release();
        assertEquals(0, lockOf("D1").getReadLockCount());
        assertEquals(0, lockOf("D2").getReadLockCount());
    }

    @Test
    public void aRequestThatReadsHoldingTheDataSharesTheDatabasesItReads() {
        databases.reading("d1");
        assertEquals(1, lockOf("D1").getReadHoldCount(), "a statement may hold its database without the data alone");
        locks.release();
        assertEquals(0, lockOf("D1").getReadLockCount());
    }

    @Test
    public void aRequestThatHoldsTheDataNeverQueuesBehindAStatementThatWaitsForADatabase()
            throws InterruptedException {
        // A statement on its way in holds the database alone; another waits to take it alone.
        final EngineDatabaseHolds coming = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch keep = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final Thread onItsWay = new Thread(new Runnable() {
            @Override
            public void run() {
                coming.takeAlone("d1");
                held.countDown();
                try {
                    keep.await(10, TimeUnit.SECONDS);
                    // It found the data shared: it keeps the database shared only, as a request that read it and
                    // now waits for the data does.
                    lockOf("D1").readLock().lock();
                    coming.releaseAlone();
                    end.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                lockOf("D1").readLock().unlock();
            }
        });
        onItsWay.start();
        assertTrue(held.await(10, TimeUnit.SECONDS));
        final EngineDatabaseHolds waiting = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final Thread alone = new Thread(new Runnable() {
            @Override
            public void run() {
                waiting.takeAlone("d1");
                waiting.releaseAlone();
            }
        });
        alone.setDaemon(true);
        alone.start();
        awaitQueued(lockOf("D1"), alone, "the statement never waited to take the database alone");
        // This request holds the data shared and reads the database while it is held alone.
        final CountDownLatch read = new CountDownLatch(1);
        final Thread reader = new Thread(new Runnable() {
            @Override
            public void run() {
                dataLock.readLock().lock();
                final EngineDatabaseHolds mine = new EngineDatabaseHolds(engineLock,
                    new EngineDataLock(dataLock, false), databaseLocks);
                mine.reading("d1");
                read.countDown();
                mine.releaseAll();
                dataLock.readLock().unlock();
            }
        });
        reader.setDaemon(true);
        reader.start();
        // It shares the database past the waiting statement, retrying while the database is held on its way in.
        awaitParked(reader, read, "the reader never waited for the database held alone");
        // The first lets the database go but for a share; the one waiting to take it alone still waits. A request
        // queued behind it would wait for good, where the share's holder waits for this request's data.
        keep.countDown();
        assertTrue(read.await(5, TimeUnit.SECONDS), "it took the database past the statement that waits");
        end.countDown();
        onItsWay.join(10_000);
        alone.join(10_000);
        assertFalse(alone.isAlive());
        locks.release();
    }

    @Test
    public void aListingOverEveryDatabaseSharesEachOne() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            engine.execute("CREATE DATABASE w1");
            engine.execute("CREATE DATABASE w2");
            final DatabaseReader displaced = DatabaseReads.bind(databases);
            try {
                final List<String> names = new ArrayList<String>();
                for (final Database database : engine.getCatalog().getAllDatabases()) {
                    assertFalse(databaseLocks.containsKey(database.getName()), "a judging walk shares nothing");
                }
                for (final Database database : engine.getCatalog().readAllDatabases()) {
                    names.add(database.getName());
                }
                assertTrue(names.contains("W1") && names.contains("W2"), names.toString());
                for (final String name : names) {
                    assertEquals(1, lockOf(name).getReadHoldCount(), name);
                }
            } finally {
                DatabaseReads.restore(displaced);
            }
            locks.release();
            assertEquals(0, lockOf("W1").getReadLockCount());
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aRequestThatHoldsAllOfTheDataAloneSharesNoDatabase() {
        locks.apply();
        databases.reading("d1");
        assertFalse(databaseLocks.containsKey("D1"), "no other statement changes anything under it");
        locks.release();
    }

    @Test
    public void aRequestThatWaitsItsTurnForADatabaseSharesNoOtherMeanwhile() throws InterruptedException {
        // A request shares two databases between two of its statements, and a statement waits to take one alone.
        final EngineDatabaseHolds other = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final CountDownLatch shared = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final CountDownLatch yielded = new CountDownLatch(1);
        final Thread sharing = new Thread(new Runnable() {
            @Override
            public void run() {
                other.reading("x1");
                other.reading("y1");
                shared.countDown();
                try {
                    go.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                other.yieldToWaiting(true);
                yielded.countDown();
                other.releaseAll();
            }
        });
        sharing.setDaemon(true);
        sharing.start();
        assertTrue(shared.await(10, TimeUnit.SECONDS));
        final EngineDatabaseHolds waiting = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final CountDownLatch taken = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final Thread alone = new Thread(new Runnable() {
            @Override
            public void run() {
                waiting.takeAlone("y1");
                taken.countDown();
                try {
                    end.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                waiting.releaseAlone();
            }
        });
        alone.setDaemon(true);
        alone.start();
        awaitQueued(lockOf("Y1"), alone, "the statement never waited to take the database alone");
        go.countDown();
        assertTrue(taken.await(10, TimeUnit.SECONDS), "the request let the database go between its statements");
        // The request waits its turn behind that statement, and shares nothing meanwhile: a statement that waits for
        // the other database would otherwise wait for a request that waits for this one.
        awaitQueued(lockOf("Y1"), sharing, "the request never waited its turn for the database");
        assertEquals(0, lockOf("X1").getReadLockCount(), "the request shares no other database while it waits");
        end.countDown();
        assertTrue(yielded.await(10, TimeUnit.SECONDS), "it shares the database again in its turn");
        sharing.join(10_000);
        alone.join(10_000);
        assertFalse(sharing.isAlive());
    }

    @Test
    public void aRequestThatHoldsTheDataTakesADatabasePastAStatementThatWaitsForIt() throws InterruptedException {
        // Another request shares the database between two of its statements, and a statement waits to take it alone.
        final EngineDatabaseHolds other = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final CountDownLatch shared = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final Thread sharing = new Thread(new Runnable() {
            @Override
            public void run() {
                other.reading("d1");
                shared.countDown();
                try {
                    done.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                other.releaseAll();
            }
        });
        sharing.start();
        assertTrue(shared.await(10, TimeUnit.SECONDS));
        final EngineDatabaseHolds waiting = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final Thread alone = new Thread(new Runnable() {
            @Override
            public void run() {
                waiting.takeAlone("d1");
                waiting.releaseAlone();
            }
        });
        alone.setDaemon(true);
        alone.start();
        awaitQueued(lockOf("D1"), alone, "the statement never waited to take the database alone");
        // This request holds the data shared, which that statement waits for after the database: it does not wait
        // behind it.
        databases.reading("d1");
        assertEquals(1, lockOf("D1").getReadHoldCount());
        locks.release();
        done.countDown();
        sharing.join(10_000);
        alone.join(10_000);
        assertFalse(alone.isAlive(), "the statement takes the database once both let it go");
    }

    @Test
    public void aStatementLocalToADatabaseHoldsItAndTheDataAloneAndSharesTheEngine() {
        locks.rest();
        databases.reading("d1");
        databases.reading("d2");
        locks.aloneInDatabase("d1");
        assertTrue(lockOf("D1").isWriteLockedByCurrentThread());
        assertTrue(dataLock.isWriteLockedByCurrentThread());
        assertEquals(1, engineLock.getReadHoldCount());
        assertFalse(engineLock.isWriteLockedByCurrentThread());
        assertEquals(0, lockOf("D2").getReadLockCount(), "it shares no other database while it waited for its own");
        assertTrue(locks.holdsDataAlone());
        assertFalse(locks.isAlone());
        // Its own database is read without another hold; another is shared as it is read.
        databases.reading("D1");
        assertEquals(0, lockOf("D1").getReadHoldCount());
        locks.rest();
        assertFalse(lockOf("D1").isWriteLocked());
        assertFalse(dataLock.isWriteLocked());
        assertEquals(1, engineLock.getReadHoldCount());
        locks.release();
        assertEquals(0, engineLock.getReadLockCount());
    }

    @Test
    public void aRequestThatTakesTheEngineAloneSharesNoDatabase() {
        locks.rest();
        databases.reading("d1");
        locks.alone();
        assertEquals(0, lockOf("D1").getReadLockCount());
        databases.reading("d1");
        assertEquals(0, lockOf("D1").getReadLockCount(), "it holds the engine alone and needs none");
        locks.release();
    }

    @Test
    public void aRequestThatSharesTheDataWaitsForAStatementThatHoldsItsDatabaseWhileItRuns()
            throws InterruptedException {
        waitsForAStatementThatHoldsItsDatabaseWhileItRuns(false);
    }

    @Test
    public void anInterruptedRequestWaitsForADatabaseTheSameWayAndKeepsItsInterrupt() throws InterruptedException {
        waitsForAStatementThatHoldsItsDatabaseWhileItRuns(true);
    }

    /**
     * A statement holds a database alone, sharing the data, for as long as it runs; a request that shares the data
     * and reads the database waits for it parked between its tries, and shares the database once the statement ends.
     */
    private void waitsForAStatementThatHoldsItsDatabaseWhileItRuns(final boolean interrupted)
            throws InterruptedException {
        final EngineDatabaseHolds other = new EngineDatabaseHolds(engineLock, new EngineDataLock(dataLock, false),
            databaseLocks);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final Thread statement = new Thread(new Runnable() {
            @Override
            public void run() {
                engineLock.readLock().lock();
                other.takeSharingData("d1");
                held.countDown();
                try {
                    done.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                dataLock.readLock().unlock();
                other.releaseAll();
                engineLock.readLock().unlock();
            }
        });
        statement.start();
        assertTrue(held.await(10, TimeUnit.SECONDS), "the statement never held its database");
        final CountDownLatch goneOn = new CountDownLatch(1);
        final boolean[] flagKept = new boolean[1];
        final int[] sharedAfter = new int[1];
        final Thread reading = new Thread(new Runnable() {
            @Override
            public void run() {
                final EngineDataLock data = new EngineDataLock(dataLock, false);
                final EngineDatabaseHolds mine = new EngineDatabaseHolds(engineLock, data, databaseLocks);
                engineLock.readLock().lock();
                data.share();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                mine.reading("d1");
                goneOn.countDown();
                flagKept[0] = Thread.interrupted();
                sharedAfter[0] = lockOf("D1").getReadHoldCount();
                mine.releaseAll();
                data.unshare();
                engineLock.readLock().unlock();
            }
        });
        reading.setDaemon(true);
        reading.start();
        awaitParked(reading, goneOn, "the request went on while the statement held the database");
        assertTrue(lockOf("D1").isWriteLocked(), "the statement holds its database");
        done.countDown();
        statement.join(10_000);
        reading.join(10_000);
        assertFalse(reading.isAlive(), "the request shares the database once the statement ends");
        assertEquals(1, sharedAfter[0], "the database, shared by the request");
        assertEquals(interrupted, flagKept[0], "the request's interrupt, as it was before the wait");
        assertFalse(lockOf("D1").isWriteLocked());
        assertEquals(0, lockOf("D1").getReadLockCount());
    }

    @Test
    public void aParkedRequestSharesNoDatabase() {
        locks.rest();
        databases.reading("d1");
        assertTrue(locks.park());
        assertEquals(0, lockOf("D1").getReadLockCount());
        locks.unpark();
        locks.release();
    }
}
