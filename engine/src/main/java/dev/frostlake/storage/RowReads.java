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
package dev.frostlake.storage;

/**
 * Where a table's storage tells the thread that reads its rows that it does. On an engine whose sessions apply
 * their changes beside each other a statement holds only the rows of the tables it changes, so a thread that holds
 * the data still while it reads shares the rows of each table it reads, from its first read of it to the moment it
 * lets the data go. A thread that holds none of the data, or all of it, reads without a word.
 */
public final class RowReads {

    private static final ThreadLocal<RowReader> READERS = new ThreadLocal<RowReader>();

    private RowReads() {
    }

    /**
     * The calling thread shares the rows it reads through {@code reader} from here on.
     *
     * @param reader what it tells
     * @return what was bound before, to hand to {@link #restore}
     */
    public static RowReader bind(final RowReader reader) {
        final RowReader displaced = READERS.get();
        READERS.set(reader);
        return displaced;
    }

    /**
     * The hold {@link #bind} was called for has ended.
     *
     * @param displaced what {@link #bind} answered
     */
    public static void restore(final RowReader displaced) {
        if (displaced == null) {
            READERS.remove();
        } else {
            READERS.set(displaced);
        }
    }

    /**
     * The calling thread is about to read a table's rows, or a stream's change records. A stream tells before it
     * takes its own monitor, which a statement that holds its records alone takes to change them.
     *
     * @param storage what holds the rows
     */
    public static void reading(final RowsLocked storage) {
        final RowReader reader = READERS.get();
        if (reader != null) {
            reader.readingRows(storage);
        }
    }
}
