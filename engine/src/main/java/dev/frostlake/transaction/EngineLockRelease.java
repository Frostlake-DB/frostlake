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

/**
 * What a statement that waits for another session's table lock gives up while it waits: the engine's own lock,
 * which the holder's requests need to commit or roll back. The concurrent engine and an in-process connection hand
 * one to the request they run (see {@link TableLockGate#register}).
 */
public interface EngineLockRelease {

    /** Gives the engine's lock up, the request's session kept as it stands. */
    void release();

    /**
     * Waits a while with the engine's lock given up, before the wait looks at the holder again.
     *
     * @param millis how long
     * @throws InterruptedException when the waiting thread is interrupted
     */
    void pause(long millis) throws InterruptedException;

    /** Takes the engine's lock back and puts the request's session in force again. */
    void reacquire();

    /**
     * Whether the calling thread only shares the engine with other requests as it stands: {@link #release} would
     * give nothing up, and a wait would keep out the very request that ends what is waited for.
     *
     * @return true where the thread may not wait holding what it holds
     */
    default boolean sharesOnly() {
        return false;
    }

    /**
     * Whether {@link #release} leaves the calling thread holding nothing a request of another session waits for:
     * the engine's lock alone is what it holds, and nothing beside it that stays held meanwhile. Work that takes
     * long and reads nothing that moves may then be done between {@link #release} and {@link #reacquire} (a dynamic
     * table's refresh computes so).
     *
     * @return true where the thread holds the engine alone and nothing else
     */
    default boolean givesAllUp() {
        return false;
    }
}
