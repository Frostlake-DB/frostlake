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

import dev.frostlake.storage.RowsLocked;
import dev.frostlake.transaction.OptimisticWriteGate;
import dev.frostlake.transaction.RowsToHold;

import java.util.Set;

/**
 * How a statement sent for itself, which computes its changes holding the engine shared and its data not at all,
 * comes to hold the data alone: all of it, or - on an engine whose statements hold the rows of single tables - the
 * rows of the tables it changes and of the streams that record them, sharing those of the tables it read, as a
 * block's statement does (see {@link EngineDataLock#take}). Another session's statement that applies to another
 * table, and a query that reads another, then run beside it. So does a statement of an open transaction, which
 * holds them to settle which tables its transaction holds from then on, and a COMMIT or a ROLLBACK of a
 * transaction that holds nothing but rows, which holds what the transaction's end writes.
 *
 * <p>A statement that holds rows and goes on to reach more - what it computed is stale and it runs again, it failed
 * and is undone, it must wait for a lock - lets the rows go and takes all of the data. Until it has it, it holds
 * none of it alone, and says so: what it computed is still in its transaction, and a statement of another session
 * that settles meanwhile must not take that for what the transaction holds.
 */
final class EngineComputingGate implements OptimisticWriteGate {

    private final EngineDataLock dataLock;
    /**
     * Whether the statement has come to hold the data alone. It stays so once the request has ended: the gate is
     * what a transaction that outlives the statement is asked by whether it is still being computed (see
     * {@code Transaction.isComputedBeside}).
     */
    private volatile boolean exclusive;
    /** Whether the request holds anything of the data alone now. */
    private boolean holds;
    /** Whether what it holds alone is the rows it named, rather than all of the data. */
    private boolean overRows;

    EngineComputingGate(final EngineDataLock dataLock) {
        this.dataLock = dataLock;
    }

    @Override
    public void holdDataShared() {
        dataLock.share();
    }

    @Override
    public void releaseDataShared() {
        dataLock.unshare();
    }

    @Override
    public void takeExclusive() {
        if (holds && overRows) {
            exclusive = false;
            holds = false;
            overRows = false;
            dataLock.release();
        }
        if (!holds) {
            dataLock.takeAll();
            holds = true;
        }
        exclusive = true;
    }

    @Override
    public void takeExclusiveOver(final RowsToHold rows, final Set<RowsLocked> read) {
        if (holds) {
            return;
        }
        if (!dataLock.byDatabase()) {
            takeExclusive();
            return;
        }
        overRows = dataLock.take(rows, read);
        holds = true;
        exclusive = true;
    }

    @Override
    public boolean isExclusive() {
        return exclusive;
    }

    /** Lets go of what the statement holds of the data alone, as its request ends. */
    void release() {
        if (!holds) {
            return;
        }
        holds = false;
        if (overRows) {
            overRows = false;
            dataLock.release();
        } else {
            dataLock.releaseAll();
        }
    }
}
