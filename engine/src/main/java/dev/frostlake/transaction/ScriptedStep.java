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
     * A DML statement of an open transaction that computes its changes beside other sessions' statements: it takes
     * the data alone to settle which tables its transaction holds, and lets it go as it ends, its changes staying in
     * the transaction.
     */
    COMPUTES_IN_TRANSACTION,

    /**
     * A COMMIT or a ROLLBACK of a transaction that holds nothing but rows: it applies or drops them holding the data
     * alone.
     */
    ENDS_TRANSACTION,

    /**
     * A CREATE TABLE … AS SELECT: its query reads as a query does, and it takes the engine alone only once it has
     * its rows, to create the table and store them (see {@link ScriptedRequest#publish}).
     */
    PUBLISHES,

    /**
     * A CREATE TABLE … AS SELECT whose query reaches nothing but tables' rows: the query reads without holding the
     * data, and the statement looks, as the query ends, whether a table it read was written while it read; where
     * one was it runs again, alone.
     */
    PUBLISHES_BESIDE,

    /**
     * A CREATE TEMPORARY TABLE … AS SELECT whose query reads a stream: reading the stream moves it on, so the
     * statement holds the data alone from its start, as a DML statement that reads a stream does, and shares the
     * engine. Where its table turns out to be its session's own it creates and stores it so; where it does not,
     * it takes the engine alone and runs again (see {@link ScriptedRequest#publish}).
     */
    PUBLISHES_HOLDING,

    /**
     * A statement that stores and reads rows, or changes a task's state, in ways that are not computed beside other
     * sessions' statements, and changes no object of the catalog: it holds the data alone and shares the engine, so
     * the statements other sessions compute without the data go on, and what they read is looked at again where it
     * was written meanwhile, as it is after any statement's changes are applied. Inside an open transaction its
     * changes stay in the transaction, and it waits for another session's lock as any statement of one does,
     * giving the data up meanwhile.
     */
    HOLDS_DATA,

    /**
     * A statement that changes the objects of its session's current database and names no other: it holds that
     * database alone, and the data, and shares the engine. The requests that read the database wait for it; those
     * of every other database go on, and what they kept of the catalog to judge their statements is dropped as
     * for any change of it.
     */
    ALONE_IN_DATABASE,

    /** Anything else: it runs alone on the engine. */
    ALONE
}
