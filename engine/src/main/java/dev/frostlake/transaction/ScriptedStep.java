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
 * What a statement of a request that runs a block or a procedure beside other sessions' requests needs of the engine
 * while it runs (see {@link ScriptedRequest}).
 */
public enum ScriptedStep {

    /** A block, a loop, a CALL of a SQL procedure: the statements it runs take what they need themselves. */
    CARRIES,

    /** A query: it reads beside the other sessions' queries, the data held still. */
    READS,

    /**
     * A query that reaches nothing but tables' rows: it reads without holding the data, so no other session's
     * statement waits for it to apply its changes, and runs again holding the data where a table it read was written
     * meanwhile (see {@link OptimisticRead}).
     */
    READS_BESIDE,

    /** A DML statement that computes its changes beside other sessions' statements (see {@link OptimisticWrite}). */
    COMPUTES,

    /**
     * A CREATE TABLE … AS SELECT: its query reads as a query does, and it takes the engine alone only once it has
     * its rows, to create the table and store them (see {@link ScriptedRequest#publish}).
     */
    PUBLISHES,

    /** Anything else: it runs alone on the engine. */
    ALONE
}
