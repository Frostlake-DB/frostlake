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
 * The holds on the engine a request that runs a block or a procedure moves between, statement by statement (see
 * {@link ScriptedRequest}); the engine's front end hands one to each such request. The request holds exactly one of
 * them at a time, and begins reading.
 */
public interface ScriptedLocks {

    /** Shares the engine and holds its data still, as a query does. */
    void read();

    /**
     * Shares the engine and holds none of its data, between two statements: a statement of another session that
     * takes the data alone does not wait for the request. It reads again where it comes to read rows
     * ({@link #readsRows}). Nothing for a request that holds nothing.
     */
    void rest();

    /** The request reads rows: one that rests holds the data still from here on, as a query does. */
    void readsRows();

    /** Shares the engine and lets its data move: a DML statement computes its changes. */
    void compute();

    /**
     * Shares the engine and takes all of its data alone: a DML statement applies what it computed. A request that
     * holds only the rows a statement named (see {@link #applyOver}) lets them go and takes all of it.
     */
    void apply();

    /**
     * Shares the engine and its data and takes alone the rows of the tables a statement changes, sharing those of
     * the tables it read: the statement applies what it computed and reaches nothing else. On an engine whose
     * statements take all of the data, and for a statement that turns out to reach more than rows, it is
     * {@link #apply}; nothing where the request holds more already.
     *
     * @param rows what tells the tables it changes, once the data is shared
     * @param read the tables it read
     */
    void applyOver(RowsToHold rows, Set<RowsLocked> read);

    /**
     * Shares the engine's data until {@link #releaseDataShared}, while the request computes: no statement of another
     * session takes the data alone meanwhile.
     */
    void holdDataShared();

    /** Lets go of what {@link #holdDataShared} took. */
    void releaseDataShared();

    /**
     * Shares the engine and takes its data alone, to change what only the request's own session reaches of the
     * catalog: its temporary table. The other sessions' statements that compute or read without the data go on.
     */
    void publish();

    /**
     * Lets go of everything while the request runs code that reaches the engine through statements alone - a
     * handler between two of its statements - where the request reads or rests and nothing more.
     *
     * @return whether the request holds nothing now; false where it held more than a read, and holds it still
     */
    boolean park();

    /** Rests again after {@link #park}; nothing for a request that is not parked. */
    void unpark();

    /**
     * Shares the engine and takes one database alone, and the data with it, for a statement that changes that
     * database's objects and names no other: the requests that read the database wait, the other databases' go
     * on. Nothing for a request that holds the engine alone.
     *
     * @param database the database's name
     */
    void aloneInDatabase(String database);

    /**
     * {@link #aloneInDatabase} sharing the data rather than holding it alone, for a statement that changes nothing
     * outside that database: the other databases' statements that change rows go on too. From here on it waits for
     * nothing - a database or a table's rows another request holds is refused, and it runs again holding all of the
     * data, through a {@link StaleComputation} from where it met them. Where statements do not take single tables'
     * rows, it is {@link #aloneInDatabase}.
     *
     * @param database the database's name
     */
    void aloneInDatabaseSharingData(String database);

    /**
     * Whether the request holds one database alone sharing the data (see {@link #aloneInDatabaseSharingData}).
     *
     * @return false where it holds all of the data alone with it, or no database
     */
    boolean sharesDataInDatabase();

    /**
     * Whether, since it was last asked, the request met something another request holds while it held one database
     * sharing the data, and holds all of the data alone with that database since (see
     * {@link #aloneInDatabaseSharingData}): what its statement changed meanwhile is to be dropped, and the statement
     * run again. Asking forgets it.
     *
     * @return true once for each such meeting
     */
    boolean takeRefusal();

    /** Keeps a refusal {@link #takeRefusal} answered, for the next to ask it. */
    void keepRefusal();

    /**
     * {@link #publish} for a statement whose table is its session's own, in a known database: it holds that database
     * alone and shares the data (see {@link #aloneInDatabaseSharingData}) where statements take single tables' rows.
     *
     * @param database the database the table belongs to
     */
    void publishInDatabase(String database);

    /** Takes the engine alone. */
    void alone();

    /**
     * Takes the engine alone for a statement that leaves the catalog as it is: what the engine's requests have read
     * of the catalog holds on.
     */
    void aloneOverRows();

    /** The statement running alone changes the catalog after all, or has done: what was read of it is dropped. */
    void catalogChanged();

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
     * reads or rests.
     */
    void yieldToWaiting();

    /** Lets go of whatever the request holds, as it ends. */
    void release();
}
