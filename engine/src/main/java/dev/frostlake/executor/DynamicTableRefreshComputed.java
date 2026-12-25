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
package dev.frostlake.executor;

import dev.frostlake.metastore.model.DynamicTableRefresh;

import java.util.List;
import java.util.Map;

/**
 * What a refresh of a dynamic table computed, before any of it shows: the rows the table will hold, what the refresh
 * changed in the rows it held, and the micro-partition each row will lie in. Computing it reads the table's state
 * and changes none of it; {@link DynamicTableRefreshRecorder#publish} puts it in place.
 *
 * <p>The partition the refresh writes and the one partition of rows kept without any are numbered only as the
 * refresh is published, so they stand here as {@link #FRESH} and {@link #WHOLE}.
 */
final class DynamicTableRefreshComputed {

    /** Stands for the partition the refresh adds, in {@link #laid}. */
    static final Long FRESH = Long.valueOf(Long.MIN_VALUE);
    /** Stands for the one partition of rows kept with none, in {@link #laid}. */
    static final Long WHOLE = Long.valueOf(Long.MIN_VALUE + 1);

    /** The refresh the rows were compared with, or null where the table held none. */
    final DynamicTableRefresh before;
    /** The rows the table will hold, each as its values; a row the refresh before held is that refresh's list. */
    final List<List<Object>> values;
    /** Each row's identity, or null where the rows are not known by one. */
    final List<String> ids;
    /** The rows as the next refresh compares them. */
    final List<List<Object>> image;
    /** The micro-partition each row will lie in. */
    final List<Long> laid;
    /** The rows inserted, copied and deleted, then the partitions added and removed; null when nothing changed. */
    final long[] changed;
    /**
     * For a refresh computed from the change of the table's input: the places, in the rows held before and rising,
     * of the rows that go, and in the rows held after, of the rows that come; null for a refresh that read its
     * query whole.
     */
    final int[] removedAt;
    final int[] addedAt;
    /**
     * For a refresh that read its query whole, the place in the rows held before of the row each row was matched with,
     * or -1; null for a refresh computed from the change of the table's input.
     */
    int[] matched;
    /** The micro-partition each row the table held lay in as the refresh was computed. */
    List<Long> heldPartitions;
    /** A hash of each row the table will hold, for a refresh computed from the change of its input; else null. */
    int[] hashes;
    /**
     * For a refresh computed from the change of the table's input, where the rows each input row answered will
     * stand (see {@link dev.frostlake.metastore.model.DynamicTableDeltaState#firstRows()}); else null.
     */
    int[] firstRows;
    /** The identities kept for each key before the refresh, which publishing brings up to date; null for none. */
    Map<Object, long[]> keyRows;
    /** The keys whose input rows changed, each with the identities of its rows now; null where there are none. */
    Map<Object, long[]> keyChanges;

    DynamicTableRefreshComputed(final DynamicTableRefresh before, final List<List<Object>> values,
                                final List<String> ids, final List<List<Object>> image, final List<Long> laid,
                                final long[] changed, final int[] removedAt, final int[] addedAt) {
        this.before = before;
        this.values = values;
        this.ids = ids;
        this.image = image;
        this.laid = laid;
        this.changed = changed;
        this.removedAt = removedAt;
        this.addedAt = addedAt;
    }
}
