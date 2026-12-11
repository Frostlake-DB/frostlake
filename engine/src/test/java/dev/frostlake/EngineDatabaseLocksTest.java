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
    public void aRequestThatHoldsTheDataSharesNoDatabase() {
        databases.reading("d1");
        assertFalse(databaseLocks.containsKey("D1"), "a statement that changes a database holds the data alone");
        locks.apply();
        databases.reading("d1");
        assertFalse(databaseLocks.containsKey("D1"));
        locks.release();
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
    public void aParkedRequestSharesNoDatabase() {
        locks.rest();
        databases.reading("d1");
        assertTrue(locks.park());
        assertEquals(0, lockOf("D1").getReadLockCount());
        locks.unpark();
        locks.release();
    }
}
