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
import dev.frostlake.transaction.RowsToHold;
import dev.frostlake.transaction.ScriptedLocks;
import dev.frostlake.transaction.StaleComputation;

import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The holds of one request on a shared engine's two locks, the engine's own and its data's (see
 * {@link ConcurrentDatabaseEngine}), as the request moves between them statement by statement. It begins reading:
 * both locks shared. Between reading, computing and applying it keeps the engine's lock, so the catalog stands
 * still through a statement; it lets everything go only to take the engine alone, and after running alone. Between
 * two statements it rests: the engine shared and none of its data, which it takes again where it reads rows.
 */
final class EngineScriptedLocks implements ScriptedLocks, LocalRefusal {

    private static final int READ = 0;
    private static final int COMPUTE = 1;
    private static final int APPLY = 2;
    private static final int ALONE = 3;
    private static final int RELEASED = 4;
    private static final int PARKED = 5;
    private static final int REST = 6;
    private static final int LOCAL = 7;

    private final ReentrantReadWriteLock engineLock;
    private final EngineDataLock dataLock;

    /** What the engine's requests have read of its catalog, which a request that runs alone may change. */
    private final CatalogReadings readings;

    /** The databases the request shares, and the one it may hold alone. */
    private final EngineDatabaseHolds databases;

    /** Whether the request changes its session's part of the catalog while it holds the data alone. */
    private boolean publishing;

    /**
     * Whether what the request holds to apply changes is the rows of the databases a statement named, with the
     * data shared, rather than all of the data.
     */
    private boolean overRows;

    /**
     * The database the request holds alone sharing the data, or null: it holds all of the data alone with its
     * database, or no database.
     */
    private String sharingIn;

    /** Whether the request met something held while it held one database sharing the data, since last asked. */
    private boolean refusedSinceAsked;

    /** What the request holds now; other sessions' threads read it. */
    private volatile int mode = READ;

    EngineScriptedLocks(final ReentrantReadWriteLock engineLock, final EngineDataLock dataLock,
                        final CatalogReadings readings, final EngineDatabaseHolds databases) {
        this.databases = databases;
        this.engineLock = engineLock;
        this.dataLock = dataLock;
        this.readings = readings;
    }

    @Override
    public void aloneInDatabase(final String database) {
        unpark();
        if (mode == ALONE || mode == LOCAL) {
            return;
        }
        published();
        if (mode == READ) {
            dataLock.unshare();
        } else if (mode == APPLY) {
            applied();
        }
        databases.takeWithAllData(database);
        // The database's part of the catalog changes from here: what was read of the catalog is dropped.
        readings.dropped();
        mode = LOCAL;
    }

    @Override
    public void aloneInDatabaseSharingData(final String database) {
        unpark();
        if (mode == ALONE || mode == LOCAL) {
            return;
        }
        if (!dataLock.byDatabase()) {
            aloneInDatabase(database);
            return;
        }
        published();
        if (mode == READ) {
            dataLock.unshare();
        } else if (mode == APPLY) {
            applied();
        }
        databases.takeSharingData(database);
        // From here it waits for nothing: what another request holds is refused, and the statement runs again
        // holding all of the data (see refused).
        databases.refuseFurther(this);
        dataLock.refuseFurther(this);
        sharingIn = database;
        // Like a statement that holds all of the data, it stores rows and changes no object: what was read of the
        // catalog holds.
        mode = LOCAL;
    }

    @Override
    public void refused() {
        final String database = sharingIn;
        stopRefusing();
        dataLock.unshare();
        databases.releaseAll();
        databases.takeWithAllData(database);
        readings.dropped();
        refusedSinceAsked = true;
        throw new StaleComputation();
    }

    @Override
    public void keepRefusal() {
        refusedSinceAsked = true;
    }

    @Override
    public boolean takeRefusal() {
        final boolean refused = refusedSinceAsked;
        refusedSinceAsked = false;
        return refused;
    }

    /** The request waits its turn again for what it reaches. */
    private void stopRefusing() {
        dataLock.refuseFurther(null);
        databases.refuseFurther(null);
        sharingIn = null;
    }

    /** Lets go of the database held alone and the data, the catalog whole again: the request rests. */
    private void leaveLocal() {
        if (mode == LOCAL) {
            if (sharingIn != null) {
                stopRefusing();
                dataLock.unshare();
            } else {
                readings.dropped();
                dataLock.releaseAll();
            }
            databases.releaseAll();
            mode = REST;
        }
    }

    @Override
    public void read() {
        unpark();
        leaveLocal();
        published();
        switch (mode) {
            case COMPUTE:
                dataLock.share();
                break;
            case APPLY:
                applied();
                dataLock.share();
                break;
            case ALONE:
                // Let go before it is shared again: a request that waits to take the engine alone goes first.
                engineLock.writeLock().unlock();
                engineLock.readLock().lock();
                dataLock.share();
                break;
            case REST:
                dataLock.share();
                break;
            default:
                break;
        }
        mode = READ;
    }

    @Override
    public void rest() {
        leaveLocal();
        published();
        switch (mode) {
            case READ:
                dataLock.unshare();
                break;
            case APPLY:
                applied();
                break;
            case ALONE:
                // Let go before it is shared again: a request that waits to take the engine alone goes first.
                engineLock.writeLock().unlock();
                engineLock.readLock().lock();
                break;
            case COMPUTE:
                break;
            default:
                return;
        }
        mode = REST;
    }

    @Override
    public void readsRows() {
        if (mode == REST) {
            dataLock.share();
            mode = READ;
        }
    }

    @Override
    public void compute() {
        unpark();
        leaveLocal();
        if (mode == APPLY) {
            // Straight from the data alone to none of it: a request that waits for the data goes first.
            published();
            applied();
            mode = COMPUTE;
            return;
        }
        if (mode == REST) {
            mode = COMPUTE;
            return;
        }
        read();
        dataLock.unshare();
        mode = COMPUTE;
    }

    @Override
    public void apply() {
        unpark();
        if (mode == LOCAL) {
            // It holds its database alone, and the data alone with it - or shares the data, and changes more than
            // its database's rows from here: it runs again holding all of the data.
            if (sharingIn != null) {
                refused();
            }
            return;
        }
        if (mode == ALONE) {
            return;
        }
        if (mode == APPLY) {
            if (overRows) {
                // It holds the rows a statement named, and from here on reaches more: it lets them go and takes
                // all of the data. Until it has it, it holds none of it alone, and says so: what it computed
                // is still in its transaction, and a statement of another session that settles meanwhile must
                // not take that for what the transaction holds.
                mode = COMPUTE;
                applied();
                dataLock.takeAll();
                mode = APPLY;
            }
            return;
        }
        if (mode == READ) {
            dataLock.unshare();
        }
        dataLock.takeAll();
        mode = APPLY;
    }

    @Override
    public void applyOver(final RowsToHold rows, final Set<RowsLocked> read) {
        unpark();
        if (mode == LOCAL && sharingIn != null) {
            refused();
        }
        if (mode == LOCAL || mode == APPLY || mode == ALONE) {
            return;
        }
        if (!dataLock.byDatabase()) {
            apply();
            return;
        }
        if (mode == READ) {
            dataLock.unshare();
        }
        overRows = dataLock.take(rows, read);
        mode = APPLY;
    }

    /** Lets go of what the request held to apply changes: all of the data, or the rows a statement named. */
    private void applied() {
        if (overRows) {
            overRows = false;
            dataLock.release();
        } else {
            dataLock.releaseAll();
        }
    }

    @Override
    public void holdDataShared() {
        unpark();
        dataLock.share();
    }

    @Override
    public void releaseDataShared() {
        dataLock.unshare();
    }

    @Override
    public void publish() {
        apply();
        if (mode == APPLY && !publishing) {
            publishing = true;
            // What is published here is a session's own temporary table: only the tables read move.
            readings.tablesDropped();
        }
    }

    @Override
    public void publishInDatabase(final String database) {
        unpark();
        if (!dataLock.byDatabase() || mode == ALONE || mode == APPLY || mode == LOCAL && !(sharesDataInDatabase() && sharingIn.equals(database))) {
            publish();
            return;
        }
        if (mode != LOCAL) {
            aloneInDatabaseSharingData(database);
        }
        if (!publishing) {
            publishing = true;
            // What is published here is a session's own temporary table: only the tables read move.
            readings.tablesDropped();
        }
    }

    /** What the request changed of the catalog is whole: a reading taken from here on holds. */
    private void published() {
        if (publishing) {
            publishing = false;
            readings.tablesDropped();
        }
    }

    @Override
    public boolean park() {
        if (mode != READ && mode != REST) {
            return false;
        }
        if (mode == READ) {
            dataLock.unshare();
        }
        engineLock.readLock().unlock();
        databases.releaseShared();
        mode = PARKED;
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Every step that takes a hold begins here: a request that was parked holds nothing, and a step that went on
     * from there as if it rested would let go of a lock the thread does not hold, take the data without the engine,
     * or run believing it holds what it never took. Resting and reading rows take nothing for a parked request.
     */
    @Override
    public void unpark() {
        if (mode != PARKED) {
            return;
        }
        dataLock.turn().standBehind(engineLock);
        engineLock.readLock().lock();
        mode = REST;
    }

    @Override
    public void alone() {
        alone(true);
    }

    @Override
    public void aloneOverRows() {
        alone(false);
    }

    @Override
    public void catalogChanged() {
        readings.dropped();
    }

    private void alone(final boolean changesCatalog) {
        unpark();
        leaveLocal();
        published();
        // It waits for the engine sharing no database (see yieldToWaiting), and needs none once it holds it.
        databases.releaseShared();
        switch (mode) {
            case READ:
                dataLock.unshare();
                engineLock.readLock().unlock();
                break;
            case COMPUTE:
            case REST:
                engineLock.readLock().unlock();
                break;
            case APPLY:
                applied();
                engineLock.readLock().unlock();
                break;
            default:
                return;
        }
        engineLock.writeLock().lock();
        if (changesCatalog) {
            readings.dropped();
        }
        mode = ALONE;
    }

    @Override
    public boolean holdsDataAlone() {
        return mode == APPLY || mode == ALONE || mode == LOCAL;
    }

    @Override
    public boolean sharesDataInDatabase() {
        return mode == LOCAL && sharingIn != null;
    }

    @Override
    public boolean isAlone() {
        return mode == ALONE;
    }

    @Override
    public void yieldToWaiting() {
        if (mode == REST || mode == READ) {
            databases.yieldToWaiting(mode == REST);
        }
        // A statement that was passed over for a database and the data is let in as one that waits for the engine
        // is: the request lets go of everything and stands behind it (see EngineWaitingTurn).
        final EngineWaitingTurn turn = dataLock.turn();
        if (mode == REST) {
            if (engineLock.hasQueuedThreads() || turn.taken()) {
                // The request waits for the engine behind one that takes it alone, and shares no database
                // meanwhile: a statement that waits for one of them shares the engine, and would keep it from
                // the request this one waits for.
                databases.releaseShared();
                engineLock.readLock().unlock();
                turn.standBehind(engineLock);
                engineLock.readLock().lock();
            }
            return;
        }
        if (mode != READ) {
            return;
        }
        if (engineLock.hasQueuedThreads() || turn.taken()) {
            databases.releaseShared();
            dataLock.unshare();
            engineLock.readLock().unlock();
            turn.standBehind(engineLock);
            engineLock.readLock().lock();
            dataLock.share();
        } else if (dataLock.hasQueuedThreads()) {
            // A statement of another session waits to apply what it computed.
            dataLock.unshare();
            dataLock.share();
        }
    }

    @Override
    public void release() {
        // Each hold is let go whatever letting go of the one before it raised: the thread serves other requests
        // after this one, and a hold of the engine left on it would keep every statement that runs alone waiting.
        final int entered = mode;
        try {
            leaveLocal();
            published();
            if (mode == READ) {
                dataLock.unshare();
            } else if (mode == APPLY) {
                applied();
            }
        } finally {
            try {
                if (entered == ALONE) {
                    engineLock.writeLock().unlock();
                } else if (entered != PARKED && entered != RELEASED) {
                    engineLock.readLock().unlock();
                }
            } finally {
                try {
                    databases.releaseAll();
                } finally {
                    mode = RELEASED;
                }
            }
        }
    }
}
