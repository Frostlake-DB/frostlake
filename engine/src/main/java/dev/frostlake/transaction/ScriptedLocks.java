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
 * The holds on the engine a request that runs a block or a procedure moves between, statement by statement (see
 * {@link ScriptedRequest}); the engine's front end hands one to each such request. The request holds exactly one of
 * them at a time, and begins reading.
 */
public interface ScriptedLocks {

    /** Shares the engine and holds its data still, as a query does. */
    void read();

    /** Shares the engine and lets its data move: a DML statement computes its changes. */
    void compute();

    /** Shares the engine and takes its data alone: a DML statement applies what it computed. */
    void apply();

    /** Takes the engine alone. */
    void alone();

    /**
     * Whether the request holds the engine's data alone, or the engine itself. Other sessions' threads ask too.
     *
     * @return true while it applies or runs alone
     */
    boolean holdsDataAlone();

    /**
     * Whether the request holds the engine alone.
     *
     * @return true while it runs alone
     */
    boolean isAlone();

    /**
     * Lets a request that waits to take the engine alone, or its data, run now, where one waits and this one only
     * reads.
     */
    void yieldToWaiting();

    /** Lets go of whatever the request holds, as it ends. */
    void release();
}
