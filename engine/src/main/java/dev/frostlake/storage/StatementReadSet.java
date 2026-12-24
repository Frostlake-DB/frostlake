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

import dev.frostlake.transaction.ScriptedRequest;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The tables whose rows the statement running on this thread has read, each with the count of writes it had when
 * the statement first read it, and the streams it has read, each with its count of changes or a mark of where the
 * read ended. A table the statement only appends to is none of them: an INSERT that reads nothing
 * of its target does not wait for, or run again after, another session's INSERT into the same table. A statement that computes its changes beside other sessions' statements keeps one: once
 * it holds the engine alone, the counts tell whether any of those tables was written since, in which case what it
 * computed is stale (see {@code OptimisticWrite}). A thread that keeps none pays one thread-local read per table it
 * reaches.
 */
public final class StatementReadSet {

    private static final ThreadLocal<Map<TableStorage, Long>> READS = new ThreadLocal<Map<TableStorage, Long>>();

    /** What else the statement read that counts its changes, each with the count it had when first read. */
    private static final ThreadLocal<Map<ChangeCounted, Long>> COUNTED = new ThreadLocal<Map<ChangeCounted, Long>>();

    /** What the statement read that tells by a mark whether it stands, each by what was read. */
    private static final ThreadLocal<Map<Object, ReadMark>> MARKED = new ThreadLocal<Map<Object, ReadMark>>();

    /** Whether the statement reached a table while another statement was applying its changes to it. */
    private static final ThreadLocal<Boolean> PART_WAY = new ThreadLocal<Boolean>();

    /**
     * Stands for the read set of a thread that may read no table's rows as they stand: one that computes from rows
     * it took earlier, holding nothing of the engine (see {@link #forbidLiveRows}). Never written.
     */
    private static final Map<TableStorage, Long> NO_LIVE_ROWS = new IdentityHashMap<TableStorage, Long>();

    /** Whether the thread reached a table's rows while it might not (see {@link #forbidLiveRows}). */
    private static final ThreadLocal<Boolean> REACHED_LIVE = new ThreadLocal<Boolean>();

    private StatementReadSet() {
    }

    /**
     * From here on the calling thread may read no table's rows, their count or their identities as they stand: it
     * computes from rows taken earlier while other sessions' statements write, and a read of the rows as they stand
     * now would be of another moment than the one it computes for, and of rows that may be part-way through a
     * change. Such a read is refused, and {@link #allowLiveRows} tells that there was one whatever became of the
     * refusal.
     *
     * @return what the thread kept as its read set before, to hand to {@link #allowLiveRows}
     */
    public static Object forbidLiveRows() {
        final Map<TableStorage, Long> displaced = READS.get();
        READS.set(NO_LIVE_ROWS);
        REACHED_LIVE.remove();
        return displaced;
    }

    /**
     * Whether the calling thread may read no table's rows as they stand (see {@link #forbidLiveRows}): what asks a
     * table's storage for a figure to plan by asks first, and plans without the figure.
     *
     * @return true between {@link #forbidLiveRows} and {@link #allowLiveRows}
     */
    public static boolean liveRowsForbidden() {
        return READS.get() == NO_LIVE_ROWS;
    }

    /**
     * Ends what {@link #forbidLiveRows} began.
     *
     * @param displaced what it answered
     * @return whether the thread reached a table's rows meanwhile
     */
    @SuppressWarnings("unchecked")
    public static boolean allowLiveRows(final Object displaced) {
        final boolean reached = REACHED_LIVE.get() != null;
        REACHED_LIVE.remove();
        if (displaced == null) {
            READS.remove();
        } else {
            READS.set((Map<TableStorage, Long>) displaced);
        }
        return reached;
    }

    /** The statement running on this thread keeps a read set from here on, empty to begin with. */
    public static void begin() {
        READS.set(new IdentityHashMap<TableStorage, Long>());
        COUNTED.set(new IdentityHashMap<ChangeCounted, Long>());
        MARKED.set(new IdentityHashMap<Object, ReadMark>());
        PART_WAY.remove();
    }

    /** The statement running on this thread keeps no read set any more. */
    public static void end() {
        READS.remove();
        COUNTED.remove();
        MARKED.remove();
        PART_WAY.remove();
    }

    /**
     * The tables and streams the statement running on this thread has read, where their rows and records are all
     * it read.
     *
     * @return what holds them, or null where the thread keeps no read set, or read something that has no lock of
     *         its own
     */
    public static Set<RowsLocked> tablesRead() {
        final Map<TableStorage, Long> reads = READS.get();
        if (reads == null || reads == NO_LIVE_ROWS) {
            return null;
        }
        final Set<RowsLocked> tables = Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());
        tables.addAll(reads.keySet());
        for (final ChangeCounted counted : COUNTED.get().keySet()) {
            if (!(counted instanceof RowsLocked)) {
                return null;
            }
            tables.add((RowsLocked) counted);
        }
        for (final Object marked : MARKED.get().keySet()) {
            if (!(marked instanceof RowsLocked)) {
                return null;
            }
            tables.add((RowsLocked) marked);
        }
        return tables;
    }

    /**
     * Whether no table the statement reached has been written since it first reached it, nor was being written as it
     * did.
     *
     * @return true when every table stands as the statement read it, and when the thread keeps no read set
     */
    public static boolean unchanged() {
        final Map<TableStorage, Long> reads = READS.get();
        if (reads == null || reads == NO_LIVE_ROWS) {
            return true;
        }
        if (PART_WAY.get() != null) {
            return false;
        }
        for (final Map.Entry<TableStorage, Long> read : reads.entrySet()) {
            if (read.getKey().writeCount() != read.getValue().longValue()) {
                return false;
            }
        }
        for (final Map.Entry<ChangeCounted, Long> read : COUNTED.get().entrySet()) {
            if (read.getKey().changeCount() != read.getValue().longValue()) {
                return false;
            }
        }
        for (final ReadMark mark : MARKED.get().values()) {
            if (!mark.stands()) {
                return false;
            }
        }
        return true;
    }

    /**
     * The statement running on this thread reads something up to a point a mark describes. The first mark of each
     * thing read is kept: a later read of it that the mark does not describe is noted by its count of changes
     * instead. The caller holds whatever keeps a change one step to a reader.
     *
     * @param read what is read
     * @param mark what the read found
     */
    public static void note(final Object read, final ReadMark mark) {
        final Map<Object, ReadMark> marked = MARKED.get();
        if (marked != null && !marked.containsKey(read)) {
            marked.put(read, mark);
        }
    }

    /**
     * The statement running on this thread reads something that has a lock of its own over what it holds, and that
     * a mark describes: a dynamic table's refreshed rows. The first mark is kept. A request that rests between two
     * of its statements holds the data from here on, as it does on reading a table's rows.
     *
     * @param read what is read
     * @param mark what the read found, taken before anything else was read of it
     */
    public static void reading(final RowsLocked read, final ReadMark mark) {
        final Map<Object, ReadMark> marked = MARKED.get();
        if (marked == null) {
            ScriptedRequest.readsRows();
            RowReads.reading(read);
            return;
        }
        if (!marked.containsKey(read)) {
            marked.put(read, mark);
        }
    }

    /**
     * The mark the statement running on this thread keeps of something it read.
     *
     * @param read what was read
     * @return the mark, or null when it keeps none or the thread keeps no read set
     */
    public static ReadMark mark(final Object read) {
        final Map<Object, ReadMark> marked = MARKED.get();
        return marked == null ? null : marked.get(read);
    }

    /**
     * The statement running on this thread reads something that counts its changes: a stream's change records or
     * its offset. The caller holds whatever keeps a change and its count one step to a reader, so the count noted
     * is that of what the statement goes on to read.
     *
     * @param read what is read
     */
    public static void note(final ChangeCounted read) {
        final Map<ChangeCounted, Long> counted = COUNTED.get();
        if (counted != null && !counted.containsKey(read)) {
            counted.put(read, Long.valueOf(read.changeCount()));
        }
    }

    /** The statement running on this thread reads a table's rows, their count or their identities. */
    static void note(final TableStorage storage) {
        final Map<TableStorage, Long> reads = READS.get();
        if (reads == NO_LIVE_ROWS) {
            REACHED_LIVE.set(Boolean.TRUE);
            throw new IllegalStateException("A computation over rows taken earlier reached the rows of table "
                + (storage == null ? "(none)" : storage.tableName()) + " as they stand");
        }
        if (storage != null) {
            // A thread that holds the data still shares the table's rows from here on.
            RowReads.reading(storage);
        }
        if (reads == null) {
            // A request between two of its statements holds the data from here on (see ScriptedRequest).
            ScriptedRequest.readsRows();
            if (storage != null) {
                // It may have held nothing until now, and then nothing took this first table's rows above.
                RowReads.reading(storage);
            }
            return;
        }
        if (storage != null && !reads.containsKey(storage)) {
            // The count first, then whether a statement is applying: one that began before the count was read and
            // has not ended is seen here, and one that begins later moves the count.
            reads.put(storage, Long.valueOf(storage.writeCount()));
            if (storage.isApplying()) {
                PART_WAY.set(Boolean.TRUE);
            }
        }
    }
}
