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

import dev.frostlake.persistence.RefreshRowsFiles;

import java.nio.file.Path;

/**
 * Where the refreshes of dynamic tables go on an engine that keeps a write-ahead log: a refresh is logged as what it
 * published (see {@link DynamicTableRefreshLog}) rather than as the statement that asked for it. The engine
 * implements it.
 */
public interface DynamicTableLogSink {

    /**
     * Whether the refreshes the calling thread's statement is about to run are logged as what each publishes: the
     * statement is one ALTER DYNAMIC TABLE … REFRESH sent for itself, or the schedule's. The refreshes of any other -
     * a block's, a procedure's, a task's body's, a CREATE's - go to the log with the statement that carries them.
     *
     * @return true where each refresh is handed to {@link #append}, and the statement itself is not logged
     */
    boolean logsRefreshes();

    /**
     * How many transaction and refresh records this run of the engine has logged: read holding the engine alone, the
     * place in the log at which the rows of every table stand as they do now.
     *
     * @return the count
     */
    long position();

    /**
     * How many checkpoints the log has had: the records before the last one are gone from it.
     *
     * @return the number of the last checkpoint
     */
    long checkpoint();

    /**
     * Whether the log and its last checkpoint hold everything the engine holds now: no work is applied that waits
     * for a checkpoint to keep it.
     *
     * @return false where a restart now would come back without some of it
     */
    boolean holdsAll();

    /** Fails where the engine has shut down: its log takes no record any more. */
    void requireOpen();

    /** Where a refresh's rows go that are too many for its record. */
    RefreshRowsFiles files();

    /**
     * Logs a refresh that has just been put in place, holding the engine alone as the refresh was published. Once it
     * returns a restart brings the refresh back.
     *
     * @param refresh  the refresh, as {@link LoggedRefresh} writes it
     * @param rows     the file that holds its rows, not yet named by a record, or null where the refresh holds them
     * @param lookedAt what {@link #position} answered at the refresh's look at its inputs
     */
    void append(byte[] refresh, Path rows, long lookedAt);
}
