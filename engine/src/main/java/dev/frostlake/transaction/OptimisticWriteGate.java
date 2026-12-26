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
package dev.frostlake.transaction;

import dev.frostlake.storage.RowsLocked;

import java.util.Set;

/**
 * How a statement that computes its changes beside other sessions' statements comes to hold the engine's data alone
 * (see {@link OptimisticWrite}): the engine's front end hands one to each such request. Such a request shares the
 * engine itself throughout, so nothing changes the catalog under it.
 */
public interface OptimisticWriteGate {

    /**
     * Shares the engine's data until {@link #releaseDataShared}, so that no statement of another session takes it
     * alone meanwhile: what the request does in between happens at no moment another statement settles. Before
     * {@link #takeExclusive} only.
     */
    void holdDataShared();

    /** Lets go of what {@link #holdDataShared} took. */
    void releaseDataShared();

    /**
     * Takes all of the engine's data alone; the request holds it so until it ends. One that holds the rows of
     * single tables lets them go and takes all of it.
     */
    void takeExclusive();

    /**
     * Takes alone the rows of the tables the statement changes and shares those of the tables it read, where the
     * engine's statements hold the rows of single tables; all of the data otherwise, and where the statement
     * turns out to reach more than rows. Called by a statement that holds none of the data alone yet, and that
     * reaches nothing but those rows until it lets go.
     *
     * @param rows what tells the tables it changes, once the data is shared
     * @param read the tables it read
     */
    void takeExclusiveOver(RowsToHold rows, Set<RowsLocked> read);

    /**
     * Whether the request holds the engine's data alone. Other sessions' threads ask too.
     *
     * @return true once {@link #takeExclusive} has run
     */
    boolean isExclusive();
}
