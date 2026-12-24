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

import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.SharedRefreshHolds;

/**
 * How one ALTER DYNAMIC TABLE … REFRESH lets the engine go while a refresh of it computes, and takes it again: the
 * statement runs alone, and what it holds of the engine is what its thread may give up for a wait (see
 * {@code TableLockGate}). While the engine is let go the thread shares no database either: it reads what it took at
 * its look, and whatever of the catalog it resolves names by it reads as it stands.
 */
final class RefreshAside {

    private final EngineLockRelease release;
    /** How a statement that shares the engine lets it go, in place of {@link #release}; null where it holds it. */
    private final SharedRefreshHolds shared;
    private final DynamicTable target;
    private final String named;
    private final boolean scheduled;
    private boolean stepped;
    private DatabaseReader displaced;

    /**
     * @param release   what the statement's thread gives up for a wait
     * @param target    the table the statement refreshes
     * @param scheduled whether the schedule sent the statement, which then refreshes no table suspended meanwhile
     */
    RefreshAside(final EngineLockRelease release, final DynamicTable target, final boolean scheduled) {
        this.release = release;
        this.shared = null;
        this.target = target;
        this.named = target.getName();
        this.scheduled = scheduled;
    }

    /**
     * For a statement that shares the engine and takes of the data what each step of a refresh needs.
     *
     * @param shared    how it takes them, and lets the engine go
     * @param target    the table the statement refreshes
     * @param scheduled whether the schedule sent the statement
     */
    RefreshAside(final SharedRefreshHolds shared, final DynamicTable target, final boolean scheduled) {
        this.release = null;
        this.shared = shared;
        this.target = target;
        this.named = target.getName();
        this.scheduled = scheduled;
    }

    /** The holds of a statement that shares the engine, or null for one that holds it alone. */
    SharedRefreshHolds shared() {
        return shared;
    }

    /** Lets the engine go: other sessions' statements run until {@link #takeBack}. */
    void letGo() {
        stepped = true;
        if (shared != null) {
            shared.letGo();
            return;
        }
        release.release();
        displaced = DatabaseReads.bind(null);
    }

    /** Takes the engine alone again, as the statement held it. */
    void takeBack() {
        if (shared != null) {
            shared.takeBack();
            return;
        }
        DatabaseReads.restore(displaced);
        displaced = null;
        release.reacquire();
    }

    /** Whether the statement has let the engine go since it began: other sessions' statements ran meanwhile. */
    boolean hasSteppedAside() {
        return stepped;
    }

    /** Whether a table is the one the statement refreshes for itself. */
    boolean isRefreshOf(final DynamicTable table) {
        return table == target;
    }

    /** The name the statement found its table by. */
    String named() {
        return named;
    }

    /** Whether the schedule's refresh of a table would be of the table the schedule refreshes for itself. */
    boolean isScheduledRefreshOf(final DynamicTable table) {
        return scheduled && table == target;
    }
}
