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

    /** The engine's lock: a thread that holds it alone may be changing the catalog. */
    private final ReentrantReadWriteLock engineLock;

    private volatile ReadOnlyBodies bodies;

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
    }

    /** A request has taken the engine alone: what was read of the catalog may not hold once it is done. */
    public void dropped() {
        bodies = null;
    }

    /**
     * The bodies the catalog's names stand for, read now or kept from an earlier request.
     *
     * @param catalog the catalog, held still by the engine's shared lock or changed by this thread alone
     * @return the bodies
     */
    static ReadOnlyBodies bodiesOf(final Catalog catalog) {
        final CatalogReadings readings = BOUND.get();
        if (readings == null || readings.engineLock.isWriteLockedByCurrentThread()) {
            return new ReadOnlyBodies(catalog);
        }
        ReadOnlyBodies read = readings.bodies;
        if (read == null) {
            read = new ReadOnlyBodies(catalog);
            readings.bodies = read;
        }
        return read;
    }
}
