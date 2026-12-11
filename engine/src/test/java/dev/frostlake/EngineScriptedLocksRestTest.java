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

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a request that runs its statements beside other sessions' requests holds of the engine's two locks while it
 * rests between two statements: the engine shared and none of its data, which it takes where it reads rows.
 */
public class EngineScriptedLocksRestTest {

    private ReentrantReadWriteLock engineLock;
    private ReentrantReadWriteLock dataLock;
    private EngineScriptedLocks locks;

    @BeforeEach
    public void setUp() {
        engineLock = new ReentrantReadWriteLock();
        dataLock = new ReentrantReadWriteLock();
        final EngineDataLock data = new EngineDataLock(dataLock, false);
        locks = new EngineScriptedLocks(engineLock, data, new CatalogReadings(engineLock),
            new EngineDatabaseHolds(engineLock, data, new ConcurrentHashMap<String, ReentrantReadWriteLock>()));
        // A request begins reading: its front end took both locks shared.
        engineLock.readLock().lock();
        dataLock.readLock().lock();
    }

    private void assertHolds(final int engineShared, final int dataShared) {
        assertEquals(engineShared, engineLock.getReadHoldCount(), "the engine, shared");
        assertEquals(dataShared, dataLock.getReadHoldCount(), "the data, shared");
        assertFalse(dataLock.isWriteLockedByCurrentThread());
        assertFalse(engineLock.isWriteLockedByCurrentThread());
    }

    @Test
    public void aRestingRequestSharesTheEngineAndHoldsNoData() {
        locks.rest();
        assertHolds(1, 0);
        assertEquals(0, dataLock.getReadLockCount(), "nothing keeps a statement that takes the data alone waiting");
        locks.release();
        assertHolds(0, 0);
    }

    @Test
    public void rowsReadWhileRestingAreReadHoldingTheData() {
        locks.rest();
        locks.readsRows();
        assertHolds(1, 1);
        locks.readsRows();
        assertHolds(1, 1);
        locks.rest();
        assertHolds(1, 0);
        locks.release();
        assertHolds(0, 0);
    }

    @Test
    public void aStatementThatComputesWithoutTheDataIsNotMadeToHoldIt() {
        locks.rest();
        locks.compute();
        locks.readsRows();
        assertHolds(1, 0);
        locks.rest();
        locks.release();
        assertHolds(0, 0);
    }

    @Test
    public void aRestingRequestReadsAppliesAndRunsAlone() {
        locks.rest();
        locks.read();
        assertHolds(1, 1);
        locks.rest();
        locks.apply();
        assertTrue(dataLock.isWriteLockedByCurrentThread());
        assertEquals(1, engineLock.getReadHoldCount());
        locks.rest();
        assertHolds(1, 0);
        locks.alone();
        assertTrue(engineLock.isWriteLockedByCurrentThread());
        assertTrue(locks.isAlone());
        locks.rest();
        assertHolds(1, 0);
        locks.release();
        assertHolds(0, 0);
    }

    @Test
    public void aParkedRequestHoldsNothingAndRestsAgain() {
        locks.rest();
        assertTrue(locks.park());
        assertHolds(0, 0);
        locks.unpark();
        assertHolds(1, 0);
        locks.read();
        assertTrue(locks.park(), "one that reads parks too");
        assertHolds(0, 0);
        locks.unpark();
        assertHolds(1, 0);
        locks.release();
        assertHolds(0, 0);
    }
}
