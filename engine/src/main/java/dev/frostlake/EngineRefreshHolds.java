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

import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.transaction.RowsToHold;
import dev.frostlake.transaction.SharedRefreshHolds;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * {@link SharedRefreshHolds} over an engine's locks. The request shares the engine when it is handed one, and holds
 * none of the data. The locks are taken in the order every request takes them: the engine, then the lock over all
 * data, then rows; a database is shared only while the thread reads the catalog holding no data, and none is
 * shared while it waits for the engine.
 */
final class EngineRefreshHolds implements SharedRefreshHolds {

    private final ReentrantReadWriteLock engineLock;
    private final EngineDataLock dataLock;
    /** What the request shares of the databases, or null where requests share none. */
    private final EngineDatabaseHolds databases;
    private DatabaseReader displaced;
    private boolean letGo;
    private boolean shares;
    private boolean publishing;
    /** Whether the publication holds the rows it named, rather than all of the data. */
    private boolean overRows;
    private int allData;

    EngineRefreshHolds(final ReentrantReadWriteLock engineLock, final EngineDataLock dataLock,
                       final EngineDatabaseHolds databases) {
        this.engineLock = engineLock;
        this.dataLock = dataLock;
        this.databases = databases;
    }

    @Override
    public void shareData() {
        if (allData == 0 && !shares) {
            dataLock.share();
            shares = true;
        }
    }

    @Override
    public void unshareData() {
        if (shares) {
            shares = false;
            dataLock.unshare();
        }
    }

    @Override
    public void letGo() {
        if (letGo || allData > 0 || shares || publishing) {
            throw new IllegalStateException("A refresh lets the engine go holding none of its data");
        }
        if (databases != null) {
            databases.releaseShared();
        }
        // What it resolves names by while it holds nothing it reads as it stands, sharing no database.
        displaced = DatabaseReads.bind(null);
        engineLock.readLock().unlock();
        letGo = true;
    }

    @Override
    public void takeBack() {
        if (!letGo) {
            return;
        }
        dataLock.turn().standBehind(engineLock);
        engineLock.readLock().lock();
        DatabaseReads.restore(displaced);
        displaced = null;
        letGo = false;
    }

    @Override
    public void takeToPublish(final Set<RowsLocked> written) {
        if (allData > 0 || publishing) {
            return;
        }
        unshareData();
        overRows = dataLock.take(new RowsToHold() {
            @Override
            public Set<RowsLocked> written() {
                return written;
            }

            @Override
            public Set<RowsLocked> readToCommit() {
                return Collections.<RowsLocked>emptySet();
            }
        }, Collections.<RowsLocked>emptySet());
        publishing = true;
    }

    @Override
    public void published() {
        if (!publishing) {
            return;
        }
        publishing = false;
        if (overRows) {
            overRows = false;
            dataLock.release();
        } else {
            dataLock.releaseAll();
        }
    }

    @Override
    public void takeAllData() {
        if (allData == 0) {
            if (publishing) {
                throw new IllegalStateException("A publication holds what it writes and takes no more");
            }
            unshareData();
            dataLock.takeAll();
        }
        allData++;
    }

    @Override
    public void releaseAllData() {
        if (allData > 0 && --allData == 0) {
            dataLock.releaseAll();
        }
    }

    @Override
    public boolean holdsAllData() {
        return allData > 0;
    }

    /** Lets go of whatever of the data the request still holds, and shares the engine again where it let it go. */
    void releaseHeld() {
        published();
        unshareData();
        if (allData > 0) {
            allData = 0;
            dataLock.releaseAll();
        }
        takeBack();
    }
}
