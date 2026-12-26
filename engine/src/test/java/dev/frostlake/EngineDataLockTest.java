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
import dev.frostlake.storage.TableStorage;
import dev.frostlake.transaction.RowsToHold;
import dev.frostlake.transaction.ScriptedRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a thread holds of an engine's data, by the lock over everything and the locks on single tables' rows under
 * it: a statement that applies changes to the tables it names holds their rows and shares the rest, and a thread
 * that holds the data still shares the rows of each table as it first reads it.
 */
public class EngineDataLockTest {

    private static final long PATIENCE_SECONDS = 120;

    private DatabaseEngine engine;
    private ReentrantReadWriteLock all;
    private final ReentrantReadWriteLock engineLock = new ReentrantReadWriteLock();
    private EngineDataLock data;
    private TableStorage first;
    private TableStorage second;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.public.first (k INT)");
        engine.execute("CREATE TABLE d.public.second (k INT)");
        engine.execute("INSERT INTO d.public.second VALUES (1)");
        first = engine.getStorageEngine().getTableStorage("D.PUBLIC.FIRST");
        second = engine.getStorageEngine().getTableStorage("D.PUBLIC.SECOND");
        all = new ReentrantReadWriteLock();
        data = new EngineDataLock(all, true);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private static Set<RowsLocked> tables(final RowsLocked... named) {
        final Set<RowsLocked> tables = Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());
        for (final RowsLocked table : named) {
            tables.add(table);
        }
        return tables;
    }

    private static RowsToHold telling(final Set<RowsLocked> written) {
        return telling(written, tables());
    }

    private static RowsToHold telling(final Set<RowsLocked> written, final Set<RowsLocked> readToCommit) {
        return new RowsToHold() {
            @Override
            public Set<RowsLocked> written() {
                return written;
            }

            @Override
            public Set<RowsLocked> readToCommit() {
                return readToCommit;
            }
        };
    }

    @Test
    public void whatAStatementReadsToCommitIsSharedWithWhatItRead() {
        assertTrue(data.take(telling(tables(first), tables(first, second)), tables()));
        assertTrue(first.rowsLock().isWriteLockedByCurrentThread(), "the table it changes, alone");
        assertEquals(1, second.rowsLock().getReadHoldCount(), "the table its COMMIT reads, shared");
        data.release();
        assertFalse(first.rowsLock().isWriteLocked());
        assertEquals(0, second.rowsLock().getReadLockCount());
    }

    @Test
    public void aStatementHoldsTheRowsItNamesAndSharesTheRest() {
        assertTrue(data.take(telling(tables(first)), tables(second)));
        assertEquals(1, all.getReadHoldCount(), "the lock over everything, shared");
        assertFalse(all.isWriteLocked());
        assertTrue(first.rowsLock().isWriteLockedByCurrentThread(), "the table it changes, alone");
        assertEquals(1, second.rowsLock().getReadHoldCount(), "the table it read, shared");

        data.release();
        assertEquals(0, all.getReadLockCount());
        assertFalse(first.rowsLock().isWriteLocked());
        assertEquals(0, second.rowsLock().getReadLockCount());
    }

    @Test
    public void twoStatementsThatNameDifferentTablesHoldThemAtOnce() throws InterruptedException {
        assertTrue(data.take(telling(tables(first)), tables()));
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    data.take(telling(tables(second)), tables());
                    data.release();
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        other.start();
        other.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(other.isAlive(), "the other statement did not wait for this one");
        assertNull(failed.get(), String.valueOf(failed.get()));
        data.release();
    }

    @Test
    public void twoStatementsThatMeetInTwoTablesWaitForTheSameOneFirst() throws InterruptedException {
        // A statement holds both tables' rows; two more come, each changing one table and reading the other.
        assertTrue(data.take(telling(tables(first, second)), tables()));
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final Thread changesFirst = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    data.take(telling(tables(first)), tables(second));
                    data.release();
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        final Thread changesSecond = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    data.take(telling(tables(second)), tables(first));
                    data.release();
                } catch (final Throwable e) {
                    failed.set(e);
                }
            }
        });
        changesFirst.start();
        changesSecond.start();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (first.rowsLock().getQueueLength() + second.rowsLock().getQueueLength() < 2) {
            assertTrue(System.nanoTime() < deadline && failed.get() == null,
                "the two statements never came to wait for the tables: " + failed.get());
            Thread.sleep(1L);
        }
        // Both wait for one table: had each waited for the table it changes, each would take that one once it is
        // free and find the other's held.
        final int forFirst = first.rowsLock().getQueueLength();
        final int forSecond = second.rowsLock().getQueueLength();
        assertTrue(forFirst == 2 && forSecond == 0 || forFirst == 0 && forSecond == 2,
            "waiting for the first table: " + forFirst + ", for the second: " + forSecond);

        data.release();
        changesFirst.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        changesSecond.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(changesFirst.isAlive() || changesSecond.isAlive(), "a statement never got its tables");
        assertNull(failed.get(), String.valueOf(failed.get()));
        assertFalse(first.rowsLock().isWriteLocked() || second.rowsLock().isWriteLocked());
        assertEquals(0, all.getReadLockCount());
    }

    @Test
    public void aStatementThatReachesMoreThanRowsTakesAllOfTheData() {
        assertFalse(data.take(telling(null), tables(second)));
        assertTrue(data.holdsAll());
        assertEquals(0, all.getReadHoldCount());
        assertEquals(0, second.rowsLock().getReadLockCount());
        data.releaseAll();
        assertFalse(all.isWriteLocked());
    }

    @Test
    public void aThreadThatHoldsTheDataStillSharesTheRowsItReads() {
        data.share();
        assertEquals(0, second.rowsLock().getReadLockCount(), "nothing before it reads");
        assertEquals(1, second.getRowCount());
        assertEquals(1, second.rowsLock().getReadHoldCount(), "the table it read");
        assertEquals(0, first.rowsLock().getReadLockCount(), "and no other");
        // Shared a second time inside the first: the rows stay to the end of the outer hold.
        data.share();
        data.unshare();
        assertEquals(1, second.rowsLock().getReadHoldCount());

        data.unshare();
        assertEquals(0, second.rowsLock().getReadLockCount());
        assertEquals(1, second.getRowCount());
        assertEquals(0, second.rowsLock().getReadLockCount(), "a thread that holds none of the data reads freely");
    }

    @Test
    public void aThreadThatHoldsAllOfTheDataTakesNoRows() {
        data.takeAll();
        assertEquals(1, second.getRowCount());
        assertEquals(0, second.rowsLock().getReadLockCount());
        data.releaseAll();
    }

    @Test
    public void aStatementThatReadsATableItDidNotNameSharesItAndIsCounted() {
        final long before = EngineDataLock.unnamedReads();
        assertTrue(data.take(telling(tables(first)), tables()));
        assertEquals(0, first.getRowCount());
        assertEquals(before, EngineDataLock.unnamedReads(), "its own table is named");
        assertEquals(1, second.getRowCount());
        assertEquals(before + 1, EngineDataLock.unnamedReads());
        assertEquals(1, second.rowsLock().getReadHoldCount());
        data.release();
        assertEquals(0, second.rowsLock().getReadLockCount());
    }

    @Test
    public void twoStatementsThatReadEachOthersTablesUnnamedDoNotWaitForGood() throws InterruptedException {
        data.waitForUnnamed(50);
        assertTrue(data.take(telling(tables(first)), tables()));
        final AtomicReference<Throwable> failed = new AtomicReference<Throwable>();
        final CountDownLatch holding = new CountDownLatch(1);
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                data.take(telling(tables(second)), tables());
                holding.countDown();
                try {
                    first.getRowCount();
                } catch (final RuntimeException refused) {
                    failed.set(refused);
                } finally {
                    data.release();
                }
            }
        });
        other.start();
        assertTrue(holding.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        other.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertTrue(failed.get() instanceof IllegalStateException, String.valueOf(failed.get()));
        assertEquals(1, second.getRowCount(), "the other statement's rows are free again");
        data.release();
    }

    @Test
    public void aRequestThatGoesFromItsRowsToAllOfTheDataHoldsNoneAloneOnTheWay() throws InterruptedException {
        final ReentrantReadWriteLock engineLock = new ReentrantReadWriteLock();
        final EngineScriptedLocks locks = new EngineScriptedLocks(engineLock, data, new CatalogReadings(engineLock),
            new EngineDatabaseHolds(engineLock, data, new ConcurrentHashMap<String, ReentrantReadWriteLock>()));
        // A request begins reading: its front end took the engine and the data shared.
        engineLock.readLock().lock();
        data.share();
        locks.applyOver(telling(tables(first)), tables());
        assertTrue(locks.holdsDataAlone());
        assertTrue(first.rowsLock().isWriteLockedByCurrentThread());

        // Another session's request shares the data meanwhile, so the request waits for all of it having let
        // its rows go: what it computed is not what its transaction holds, and it says it holds nothing alone.
        final AtomicReference<Boolean> seenAlone = new AtomicReference<Boolean>();
        final CountDownLatch sharing = new CountDownLatch(1);
        final Thread other = new Thread(new Runnable() {
            @Override
            public void run() {
                all.readLock().lock();
                try {
                    sharing.countDown();
                    final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
                    while (first.rowsLock().isWriteLocked() && System.nanoTime() < patience) {
                        Thread.sleep(2);
                    }
                    seenAlone.set(Boolean.valueOf(locks.holdsDataAlone()));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    all.readLock().unlock();
                }
            }
        });
        other.start();
        assertTrue(sharing.await(PATIENCE_SECONDS, TimeUnit.SECONDS));
        locks.apply();
        other.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertEquals(Boolean.FALSE, seenAlone.get(), "the request held none of the data alone on the way");
        assertTrue(data.holdsAll());
        assertTrue(locks.holdsDataAlone());
        assertFalse(first.rowsLock().isWriteLocked());
        locks.release();
        assertFalse(all.isWriteLocked());
        assertEquals(0, engineLock.getReadLockCount());
    }

    @Test
    public void anEngineWhoseStatementsTakeAllOfTheDataKeepsNoRowLocks() {
        final EngineDataLock whole = new EngineDataLock(all, false);
        whole.share();
        assertEquals(1, second.getRowCount());
        assertEquals(0, second.rowsLock().getReadLockCount());
        whole.unshare();
        assertEquals(0, all.getReadLockCount());
    }

    @Test
    public void theFirstTableARestingRequestReadsIsShared() {
        final EngineScriptedLocks locks = new EngineScriptedLocks(engineLock, data,
            new CatalogReadings(engineLock),
            new EngineDatabaseHolds(engineLock, data, new ConcurrentHashMap<String, ReentrantReadWriteLock>()));
        engineLock.readLock().lock();
        data.share();
        ScriptedRequest.begin(locks);
        try {
            locks.rest();
            second.scan();
            assertEquals(1, second.rowsLock().getReadHoldCount(), "the first table it reads");
            first.scan();
            assertEquals(1, first.rowsLock().getReadHoldCount(), "the next");
        } finally {
            ScriptedRequest.end();
            locks.release();
        }
        assertEquals(0, second.rowsLock().getReadLockCount());
    }
}
