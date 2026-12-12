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
package dev.frostlake.executor;

import dev.frostlake.metastore.Catalog;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * What the requests of one shared engine have read of its catalog to judge what a statement's names reach (see
 * {@link ReadOnlyBodies}), kept for as long as the catalog stands: every request reads the same routines, views,
 * policies and tables, and reading them again for each statement costs a walk of every schema.
 *
 * <p>The catalog changes only under a request that holds the engine alone. Such a request drops what is kept as it
 * takes the engine, and reads the catalog afresh for itself while it holds it; what the next request reads is kept
 * again.
 */
public final class CatalogReadings {

    private static final ThreadLocal<CatalogReadings> BOUND = new ThreadLocal<CatalogReadings>();

    /**
     * Set on a thread that holds the engine alone for a statement that leaves the catalog as it is: what was read
     * of the catalog holds for it, and what it reads holds for the requests after it.
     */
    private static final ThreadLocal<Boolean> STILL = new ThreadLocal<Boolean>();

    /** The engine's lock: a thread that holds it alone may be changing the catalog. */
    private final ReentrantReadWriteLock engineLock;

    private volatile ReadOnlyBodies bodies;

    /** Held by the request reading the catalog for a reading to keep. */
    private final Object reading = new Object();

    /** How many times the catalog was about to change, or had changed: a reading taken across one is not kept. */
    private long changes;

    /**
     * @param engineLock the lock a request holds alone while it may change the catalog
     */
    public CatalogReadings(final ReentrantReadWriteLock engineLock) {
        this.engineLock = engineLock;
    }

    /**
     * The request running on this thread is one of the engine's whose readings these are.
     *
     * @param readings the engine's readings
     */
    public static void bind(final CatalogReadings readings) {
        BOUND.set(readings);
    }

    /** The request running on this thread has ended. */
    public static void unbind() {
        BOUND.remove();
        STILL.remove();
    }

    /**
     * The statement this thread runs alone leaves the catalog as it is, or no longer does: a statement it reached
     * may change it, or it has ended.
     *
     * @param still whether the catalog stays as it is while the thread holds the engine alone
     */
    public static void still(final boolean still) {
        if (still) {
            STILL.set(Boolean.TRUE);
        } else {
            STILL.remove();
        }
    }

    /**
     * A request is about to change the catalog, or has changed it: what was read of it may not hold. A request that
     * changes the catalog beside others that read it says so before its first change and after its last, so a
     * reading taken while it changed is not kept either.
     */
    public synchronized void dropped() {
        changes++;
        bodies = null;
    }

    /**
     * A session is about to make or drop a temporary table of its own, or has done: the tables read may not hold,
     * while the rest of what was read does - such a table carries nothing another part of the reading holds.
     */
    public synchronized void tablesDropped() {
        final ReadOnlyBodies kept = bodies;
        if (kept != null) {
            kept.tablesDropped();
        }
    }

    private synchronized long changes() {
        return changes;
    }

    /**
     * How many times the catalog was given to a request to change, as the engine of the calling thread's request
     * counts them: what was read of the catalog between two equal answers is what it holds still.
     *
     * @return the count, or -1 on a thread that runs no request of an engine that shares
     */
    public static long changesSeen() {
        final CatalogReadings readings = BOUND.get();
        return readings == null ? -1 : readings.changes();
    }

    /** Keeps a reading where the catalog has not changed since it was begun. */
    private synchronized void keep(final ReadOnlyBodies read, final long begunAt) {
        if (changes == begunAt) {
            bodies = read;
        }
    }

    /**
     * The bodies the catalog's names stand for, read now or kept from an earlier request.
     *
     * @param catalog the catalog, held still by the engine's shared lock or changed by this thread alone
     * @return the bodies
     */
    static ReadOnlyBodies bodiesOf(final Catalog catalog) {
        final CatalogReadings readings = BOUND.get();
        if (readings == null || readings.engineLock.isWriteLockedByCurrentThread() && STILL.get() == null) {
            return new ReadOnlyBodies(catalog);
        }
        ReadOnlyBodies read = readings.bodies;
        if (read == null) {
            // One request reads for all that wait: a reading dropped under many requests is read once, not once
            // by each of them.
            synchronized (readings.reading) {
                read = readings.bodies;
                if (read == null) {
                    final long begunAt = readings.changes();
                    read = new ReadOnlyBodies(catalog);
                    readings.keep(read, begunAt);
                }
            }
        }
        return read;
    }
}
