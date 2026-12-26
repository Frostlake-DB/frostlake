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

/**
 * The lock a wrapper serves an engine's requests under, as one that runs alone takes it: work the engine starts on a
 * thread of its own - a scheduled task run, an alert's evaluation, a dynamic table's refresh, a checkpoint - takes it
 * too, before the engine's monitor, so that it never runs beside a request (see
 * {@link DatabaseEngine#setExclusiveLock}).
 */
public interface ExclusiveEngineLock {

    /**
     * Takes the lock for the calling thread, reentrantly. A thread that holds the lock shared only cannot take it
     * alone; it goes on under what it holds.
     *
     * @return whether the lock was taken, to be given back with {@link #release}
     */
    boolean acquire();

    /** Gives back a lock {@link #acquire} took. */
    void release();

    /**
     * Takes the lock shared, with the engine's data, as a request that only reads holds them: for a look the engine
     * takes on a thread of its own, which changes nothing and need keep no session's statement waiting. A thread
     * that holds the lock already goes on under what it holds.
     *
     * @return whether the lock was taken, to be given back with {@link #releaseShared}
     */
    boolean acquireShared();

    /** Gives back a lock {@link #acquireShared} took. */
    void releaseShared();

    /**
     * Whether the calling thread holds enough of the lock that nothing another request does can change the catalog,
     * a table's rows or the write-ahead log meanwhile: the lock alone, or the engine's data, alone or shared. A
     * request that shares the lock and reads without holding the data does not: another session's statement may
     * apply its changes beside it.
     *
     * @return true where the engine stands still for the calling thread
     */
    boolean keepsStill();

    /**
     * Whether the calling thread holds the lock, or the engine's data, alone where other requests could share it:
     * every other session's statement waits for it. A lock that is the engine's monitor answers false - there every
     * statement takes its turn, a query as any other.
     *
     * @return true where the calling thread keeps the other sessions' queries waiting
     */
    default boolean keepsQueriesWaiting() {
        return false;
    }

    /**
     * Whether a statement sent to the engine itself, by a caller that holds nothing of the lock, takes it alone:
     * so where in-process clients reach the engine beside the wrapper, which then run one at a time as they did on
     * the engine's monitor.
     *
     * @return true where such a statement takes the lock
     */
    boolean guardsCallers();

    /**
     * Lets the requests that wait for the lock have it before the calling thread asks for it again: for work that
     * takes the lock alone several times in a row - the dynamic tables' sweep, one due table after the other - called
     * between two of them by a thread that holds nothing of the lock. It comes back once every request that waited
     * when it was called has been given the lock. This default comes back at once.
     */
    default void standBehindWaiting() {
    }
}
