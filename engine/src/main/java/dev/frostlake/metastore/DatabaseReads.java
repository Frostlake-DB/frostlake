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
package dev.frostlake.metastore;

/**
 * Where the catalog tells the request running on a thread which database it is about to read. On an engine whose
 * requests run beside each other a statement that changes one database's objects and names no other takes that
 * database alone and shares the engine, so the other databases' sessions run on: every request therefore shares
 * each database it reads by name, from its first look at it to the next point where it lets a waiting statement
 * in. A thread that runs no such request - an engine driven directly, a request that holds the engine alone -
 * reads without a word, and so does a walk over every database: that is made holding the engine's data, which
 * such a statement holds too, or for a reading of the catalog that is not kept where the catalog changed while it
 * was taken (see {@code CatalogReadings}).
 */
public final class DatabaseReads {

    private static final ThreadLocal<DatabaseReader> READERS = new ThreadLocal<DatabaseReader>();

    private DatabaseReads() {
    }

    /**
     * The request running on this thread shares the databases it reads through {@code reader}.
     *
     * @param reader its holds
     * @return what was bound before, to hand to {@link #restore}
     */
    public static DatabaseReader bind(final DatabaseReader reader) {
        final DatabaseReader displaced = READERS.get();
        READERS.set(reader);
        return displaced;
    }

    /**
     * The request {@link #bind} was called for has ended.
     *
     * @param displaced what {@link #bind} answered
     */
    public static void restore(final DatabaseReader displaced) {
        if (displaced == null) {
            READERS.remove();
        } else {
            READERS.set(displaced);
        }
    }

    /** Whether the request running on this thread shares the databases it reads. */
    public static boolean shares() {
        return READERS.get() != null;
    }

    /**
     * Whether a database stands still for the request running on this thread.
     *
     * @param database the database's name
     * @return true when the request holds it, or shares no databases
     */
    public static boolean holds(final String database) {
        final DatabaseReader reader = READERS.get();
        return reader == null || reader.holds(database);
    }

    /**
     * The calling thread is about to read a database's part of the catalog.
     *
     * @param database the database's name, or null for none
     */
    public static void reading(final String database) {
        final DatabaseReader reader = READERS.get();
        if (reader != null && database != null) {
            reader.reading(database);
        }
    }

}
