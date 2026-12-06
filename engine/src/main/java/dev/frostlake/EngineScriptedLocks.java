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
import dev.frostlake.transaction.ScriptedLocks;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The holds of one request on a shared engine's two locks, the engine's own and its data's (see
 * {@link ConcurrentDatabaseEngine}), as the request moves between them statement by statement. It begins reading:
 * both locks shared. Between reading, computing and applying it keeps the engine's lock, so the catalog stands
 * still through a statement; it lets everything go only to take the engine alone, and after running alone.
 */
final class EngineScriptedLocks implements ScriptedLocks {

    private static final int READ = 0;
    private static final int COMPUTE = 1;
    private static final int APPLY = 2;
    private static final int ALONE = 3;
    private static final int RELEASED = 4;

    private final ReentrantReadWriteLock engineLock;
    private final ReentrantReadWriteLock dataLock;

    /** What the engine's requests have read of its catalog, which a request that runs alone may change. */
    private final CatalogReadings readings;

    /** What the request holds now; other sessions' threads read it. */
    private volatile int mode = READ;

    EngineScriptedLocks(final ReentrantReadWriteLock engineLock, final ReentrantReadWriteLock dataLock,
                        final CatalogReadings readings) {
        this.engineLock = engineLock;
        this.dataLock = dataLock;
        this.readings = readings;
    }

    @Override
    public void read() {
        switch (mode) {
            case COMPUTE:
                dataLock.readLock().lock();
                break;
            case APPLY:
                dataLock.writeLock().unlock();
                dataLock.readLock().lock();
                break;
            case ALONE:
                // Let go before it is shared again: a request that waits to take the engine alone goes first.
                engineLock.writeLock().unlock();
                engineLock.readLock().lock();
                dataLock.readLock().lock();
                break;
            default:
                break;
        }
        mode = READ;
    }

    @Override
    public void compute() {
        read();
        dataLock.readLock().unlock();
        mode = COMPUTE;
    }

    @Override
    public void apply() {
        if (mode == APPLY || mode == ALONE) {
            return;
        }
        if (mode == READ) {
            dataLock.readLock().unlock();
        }
        dataLock.writeLock().lock();
        mode = APPLY;
    }

    @Override
    public void alone() {
        switch (mode) {
            case READ:
                dataLock.readLock().unlock();
                engineLock.readLock().unlock();
                break;
            case COMPUTE:
                engineLock.readLock().unlock();
                break;
            case APPLY:
                dataLock.writeLock().unlock();
                engineLock.readLock().unlock();
                break;
            default:
                return;
        }
        engineLock.writeLock().lock();
        readings.dropped();
        mode = ALONE;
    }

    @Override
    public boolean holdsDataAlone() {
        return mode == APPLY || mode == ALONE;
    }

    @Override
    public boolean isAlone() {
        return mode == ALONE;
    }

    @Override
    public void yieldToWaiting() {
        if (mode != READ) {
            return;
        }
        if (engineLock.hasQueuedThreads()) {
            dataLock.readLock().unlock();
            engineLock.readLock().unlock();
            engineLock.readLock().lock();
            dataLock.readLock().lock();
        } else if (dataLock.hasQueuedThreads()) {
            // A statement of another session waits to apply what it computed.
            dataLock.readLock().unlock();
            dataLock.readLock().lock();
        }
    }

    @Override
    public void release() {
        switch (mode) {
            case READ:
                dataLock.readLock().unlock();
                engineLock.readLock().unlock();
                break;
            case COMPUTE:
                engineLock.readLock().unlock();
                break;
            case APPLY:
                dataLock.writeLock().unlock();
                engineLock.readLock().unlock();
                break;
            case ALONE:
                engineLock.writeLock().unlock();
                break;
            default:
                break;
        }
        mode = RELEASED;
    }
}
