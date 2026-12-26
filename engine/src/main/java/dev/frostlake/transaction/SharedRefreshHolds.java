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
 * What a statement that refreshes a dynamic table holds step by step, on an engine whose sessions compute beside
 * each other and whose statements hold the rows of single tables: it shares the engine throughout - it changes no
 * object of the catalog a statement of another session reads without holding the data, but the table's own rows -
 * and takes of the data what each step needs. The engine's front end hands one to the request (see
 * {@link SharedRefresh}).
 *
 * <p>A look shares the data: nothing of the catalog changes, no statement applies to a table the look reads from
 * its first read of it on, and the rows of every table read are held together when the look ends, so what it took
 * is of one moment. A computation holds nothing, the engine neither. A publication shares the data and takes alone
 * the rows of what it writes - the dynamic table and the streams on it - as a DML statement that applies its
 * changes holds its table and the streams that record it. A refresh that reads its whole query holds all of the
 * data alone from its look to its publication, as a statement does that reaches more than rows.
 */
public interface SharedRefreshHolds {

    /** Shares all of the data, and from its first read of each the rows of the tables the thread reads. */
    void shareData();

    /** Lets go of what {@link #shareData} took. */
    void unshareData();

    /** Lets go of the engine: the thread holds nothing of it until {@link #takeBack}. It holds none of the data. */
    void letGo();

    /** Shares the engine again. */
    void takeBack();

    /**
     * Shares the data and takes alone the rows of what a publication writes; all of the data where one of them
     * cannot be taken so.
     *
     * @param written the dynamic table and the streams on it
     */
    void takeToPublish(Set<RowsLocked> written);

    /** Lets go of what {@link #takeToPublish} took. */
    void published();

    /**
     * Takes all of the data alone, for a refresh that reads more than the rows a look took: no other statement
     * writes anything until {@link #releaseAllData}. Counted: a refresh inside one that holds it takes nothing.
     */
    void takeAllData();

    /** Lets go of what the matching {@link #takeAllData} took. */
    void releaseAllData();

    /**
     * Whether the thread holds all of the data alone.
     *
     * @return true between {@link #takeAllData} and its {@link #releaseAllData}
     */
    boolean holdsAllData();
}
