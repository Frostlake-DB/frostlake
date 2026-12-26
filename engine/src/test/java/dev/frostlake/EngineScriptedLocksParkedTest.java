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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a request that let go of everything - parked, while its handler runs code of its own - holds once a step asks
 * for more without resting it first: the step takes the engine again before anything else, so the request never
 * holds the data without the engine, nor runs as if alone holding nothing. And what the request's thread holds after
 * its end, whatever letting go raised: nothing.
 */
public class EngineScriptedLocksParkedTest {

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
        // A request begins reading: its front end took both locks shared. Then its handler runs code of its own.
        engineLock.readLock().lock();
        dataLock.readLock().lock();
        assertTrue(locks.park());
        assertHolds(0, 0);
    }

    private void assertHolds(final int engineShared, final int dataShared) {
        assertEquals(engineShared, engineLock.getReadHoldCount(), "the engine, shared");
        assertEquals(dataShared, dataLock.getReadHoldCount(), "the data, shared");
        assertFalse(dataLock.isWriteLockedByCurrentThread(), "the data, alone");
        assertFalse(engineLock.isWriteLockedByCurrentThread(), "the engine, alone");
    }

    private void assertNothingHeld() {
        assertHolds(0, 0);
        assertEquals(0, engineLock.getReadLockCount(), "no thread shares the engine");
        assertEquals(0, dataLock.getReadLockCount(), "no thread shares the data");
        for (final ReentrantReadWriteLock database : databaseLocks.values()) {
            assertEquals(0, database.getReadLockCount(), "no thread shares a database");
            assertFalse(database.isWriteLocked(), "no thread holds a database alone");
        }
    }

    @Test
    public void aParkedRequestThatReadsSharesTheEngineAndTheData() {
        locks.read();
        assertHolds(1, 1);
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatComputesSharesTheEngineAndHoldsNoData() {
        locks.compute();
        assertHolds(1, 0);
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatAppliesSharesTheEngineAndHoldsTheDataAlone() {
        locks.apply();
        assertEquals(1, engineLock.getReadHoldCount(), "the engine, shared");
        assertTrue(dataLock.isWriteLockedByCurrentThread(), "the data, alone");
        assertTrue(locks.holdsDataAlone());
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatPublishesSharesTheEngineAndHoldsTheDataAlone() {
        locks.publish();
        assertEquals(1, engineLock.getReadHoldCount(), "the engine, shared");
        assertTrue(dataLock.isWriteLockedByCurrentThread(), "the data, alone");
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatRunsAloneHoldsTheEngineAlone() {
        locks.alone();
        assertTrue(engineLock.isWriteLockedByCurrentThread(), "the engine, alone");
        assertTrue(locks.isAlone());
        assertEquals(0, engineLock.getReadHoldCount(), "the engine, shared");
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatRunsAloneOverRowsHoldsTheEngineAlone() {
        locks.aloneOverRows();
        assertTrue(engineLock.isWriteLockedByCurrentThread(), "the engine, alone");
        assertTrue(locks.isAlone());
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatChangesOneDatabaseSharesTheEngineAndHoldsThatDatabaseAndTheDataAlone() {
        locks.aloneInDatabase("d1");
        assertEquals(1, engineLock.getReadHoldCount(), "the engine, shared");
        assertTrue(dataLock.isWriteLockedByCurrentThread(), "the data, alone");
        assertTrue(databaseLocks.get("D1").isWriteLockedByCurrentThread(), "the database, alone");
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatHoldsTheDataWhileItComputesSharesTheEngine() {
        locks.holdDataShared();
        assertHolds(1, 1);
        locks.releaseDataShared();
        assertHolds(1, 0);
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestThatRestsOrReadsRowsHoldsNothing() {
        locks.rest();
        assertHolds(0, 0);
        locks.readsRows();
        assertHolds(0, 0);
        locks.yieldToWaiting();
        assertHolds(0, 0);
        assertFalse(locks.park(), "it is parked already");
        locks.unpark();
        assertHolds(1, 0);
        locks.release();
        assertNothingHeld();
    }

    @Test
    public void aParkedRequestEndsHoldingNothing() {
        locks.release();
        assertNothingHeld();
        locks.unpark();
        assertNothingHeld();
    }

    @Test
    public void aRequestWhoseDataCannotBeLetGoStillLetsGoOfTheEngineAndItsDatabases() {
        locks.unpark();
        locks.read();
        databases.reading("d1");
        assertEquals(1, databaseLocks.get("D1").getReadHoldCount(), "the database, shared");
        // What the request believes it holds of the data is gone already: letting it go raises.
        dataLock.readLock().unlock();
        assertThrows(IllegalMonitorStateException.class, new Executable() {
            @Override
            public void execute() {
                locks.release();
            }
        });
        assertNothingHeld();
        // The thread's next request begins as any does.
        assertFalse(locks.park(), "a request that ended holds nothing to let go of");
    }

    @Test
    public void aRequestWhoseDatabaseCannotBeLetGoStillLetsGoOfTheEngine() {
        locks.unpark();
        locks.aloneInDatabase("d1");
        // The database it believes it holds alone is gone already: letting it go raises.
        databaseLocks.get("D1").writeLock().unlock();
        assertThrows(IllegalMonitorStateException.class, new Executable() {
            @Override
            public void execute() {
                locks.release();
            }
        });
        assertHolds(0, 0);
        assertEquals(0, engineLock.getReadLockCount(), "no thread shares the engine");
        assertFalse(dataLock.isWriteLocked(), "no thread holds the data alone");
    }
}
