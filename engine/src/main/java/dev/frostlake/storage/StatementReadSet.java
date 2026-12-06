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

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The tables whose rows the statement running on this thread has read, each with the count of writes it had when
 * the statement first read it. A table the statement only appends to is none of them: an INSERT that reads nothing
 * of its target does not wait for, or run again after, another session's INSERT into the same table. A statement that computes its changes beside other sessions' statements keeps one: once
 * it holds the engine alone, the counts tell whether any of those tables was written since, in which case what it
 * computed is stale (see {@code OptimisticWrite}). A thread that keeps none pays one thread-local read per table it
 * reaches.
 */
public final class StatementReadSet {

    private static final ThreadLocal<Map<TableStorage, Long>> READS = new ThreadLocal<Map<TableStorage, Long>>();

    /** Whether the statement reached a table while another statement was applying its changes to it. */
    private static final ThreadLocal<Boolean> PART_WAY = new ThreadLocal<Boolean>();

    private StatementReadSet() {
    }

    /** The statement running on this thread keeps a read set from here on, empty to begin with. */
    public static void begin() {
        READS.set(new IdentityHashMap<TableStorage, Long>());
        PART_WAY.remove();
    }

    /** The statement running on this thread keeps no read set any more. */
    public static void end() {
        READS.remove();
        PART_WAY.remove();
    }

    /**
     * Whether no table the statement reached has been written since it first reached it, nor was being written as it
     * did.
     *
     * @return true when every table stands as the statement read it, and when the thread keeps no read set
     */
    public static boolean unchanged() {
        final Map<TableStorage, Long> reads = READS.get();
        if (reads == null) {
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
        return true;
    }

    /** The statement running on this thread reads a table's rows, their count or their identities. */
    static void note(final TableStorage storage) {
        final Map<TableStorage, Long> reads = READS.get();
        if (reads != null && storage != null && !reads.containsKey(storage)) {
            // The count first, then whether a statement is applying: one that began before the count was read and
            // has not ended is seen here, and one that begins later moves the count.
            reads.put(storage, Long.valueOf(storage.writeCount()));
            if (storage.isApplying()) {
                PART_WAY.set(Boolean.TRUE);
            }
        }
    }
}
