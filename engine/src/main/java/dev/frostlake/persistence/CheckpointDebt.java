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

package dev.frostlake.persistence;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What a statement read that its write-ahead log record cannot read again. The log replays a statement from its text,
 * so a restart would call a function written in a handler language again, which may answer otherwise, and read a stage's
 * files as they are then, where the log could not take what the statement read of them (see
 * {@link dev.frostlake.executor.RecordedReads}). A statement that read such a thing owes a
 * checkpoint once it is logged, which keeps what it wrote as it wrote it (see DatabaseEngine). The debt is noted on
 * the calling thread, where the statement runs.
 */
public final class CheckpointDebt {

    private static final ThreadLocal<Boolean> OWED = new ThreadLocal<Boolean>();

    private static final ThreadLocal<Boolean> OWED_UNLOGGED = new ThreadLocal<Boolean>();

    /** The view streams the thread's statement re-bound, each by its name in full, in the order it did. */
    private static final ThreadLocal<Set<String>> REBOUND = new ThreadLocal<Set<String>>();

    private CheckpointDebt() {
    }

    /** Notes that the statement running on this thread read what a replay cannot read again. */
    public static void owe() {
        OWED.set(Boolean.TRUE);
    }

    /**
     * Whether the statement running on this thread owes a checkpoint, the debt cleared.
     *
     * @return whether it read what a replay cannot read again
     */
    public static boolean settle() {
        final boolean owed = Boolean.TRUE.equals(OWED.get());
        OWED.remove();
        return owed;
    }

    /**
     * Notes that the statement running on this thread changed what no log record carries, whether the log keeps the
     * statement or not: a read of a view stream, or SYSTEM$STREAM_HAS_DATA, that re-bound it to the tables its view's
     * names read now. A replay would leave the stream bound as it was, so the statement owes a checkpoint, which keeps
     * the stream as the re-bind left it.
     */
    public static void oweUnlogged() {
        OWED_UNLOGGED.set(Boolean.TRUE);
    }

    /**
     * Notes that the statement running on this thread re-bound a view stream, as {@link #oweUnlogged} does, and which:
     * a checkpoint waits for the transactions open now, and the log keeps the re-bind until then.
     *
     * @param database the stream's database
     * @param schema   the stream's schema
     * @param stream   the stream's name
     */
    public static void oweRebind(final String database, final String schema, final String stream) {
        oweUnlogged();
        Set<String> rebound = REBOUND.get();
        if (rebound == null) {
            rebound = new LinkedHashSet<String>();
            REBOUND.set(rebound);
        }
        rebound.add(quoted(database) + "." + quoted(schema) + "." + quoted(stream));
    }

    private static String quoted(final String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    /**
     * The view streams the statement running on this thread re-bound, forgotten here.
     *
     * @return their names in full, each part in double quotes
     */
    public static List<String> takeRebound() {
        final Set<String> rebound = REBOUND.get();
        REBOUND.remove();
        return rebound == null ? Collections.<String>emptyList() : new ArrayList<String>(rebound);
    }

    /**
     * Whether the statement running on this thread owes a checkpoint for what it changed that no log record carries,
     * the debt cleared (see {@link #oweUnlogged}).
     *
     * @return whether it changed such state
     */
    public static boolean settleUnlogged() {
        final boolean owed = Boolean.TRUE.equals(OWED_UNLOGGED.get());
        OWED_UNLOGGED.remove();
        return owed;
    }
}
