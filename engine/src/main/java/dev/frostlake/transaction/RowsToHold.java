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
 * What tells which tables' rows a statement changes, and which it reads to commit, from the moment it holds them to
 * the moment it lets go: a DML statement that applies what it computed, or a COMMIT. It is asked by a thread that
 * shares the engine's data, so no table changes its place meanwhile.
 */
public interface RowsToHold {

    /**
     * The tables whose rows the statement changes.
     *
     * @return their storage, or null where the statement reaches more than rows of tables - a stream that records
     *         a table's changes, what a statement left to do as its transaction ends - and takes all of the data
     */
    Set<RowsLocked> written();

    /**
     * The tables whose rows the statement reads while it holds those it changes: the parents and the children its
     * COMMIT judges foreign keys by. Asked after {@link #written} answered tables.
     *
     * @return their storage, some of which the statement may change as well
     */
    Set<RowsLocked> readToCommit();
}
