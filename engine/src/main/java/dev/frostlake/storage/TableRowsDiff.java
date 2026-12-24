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

import java.util.Arrays;

/**
 * What changed between two states of one table's rows: the positions, in the earlier state, of the rows that are
 * gone and, in the later one, of the rows that are new. A row rewritten in place - the same identity, another row -
 * is gone at its old position and new at its new one. Every other row is in both states, and those rows stand in
 * the same order in both.
 *
 * <p>The two states are walked from the first position their lists do not share (see {@link ChunkedList}), so a
 * table that was appended to is compared over its last chunk and the rows appended alone.
 */
public final class TableRowsDiff {

    private final int[] removed;
    private final int[] added;

    private TableRowsDiff(final int[] removed, final int[] added) {
        this.removed = removed;
        this.added = added;
    }

    /**
     * The changes from one state of a table's rows to a later one.
     *
     * @param before the earlier state, whose identities rise (see {@link TableRowsState#idsRise})
     * @param now    the later state of the same storage
     * @return the changes, or null where the later state's identities do not rise from the first position compared
     *         on, so that the rows cannot be followed by their identities
     */
    public static TableRowsDiff between(final TableRowsState before, final TableRowsState now) {
        final int oldSize = before.size();
        final int newSize = now.size();
        final int shared = Math.min(Math.min(now.leadingSharedWith(before), oldSize), newSize);
        int[] removed = new int[16];
        int removedCount = 0;
        int[] added = new int[16];
        int addedCount = 0;
        int i = shared;
        int j = shared;
        long last = shared > 0 ? now.id(shared - 1) : Long.MIN_VALUE;
        boolean first = shared == 0;
        while (j < newSize) {
            final long newId = now.id(j);
            if (!first && newId <= last) {
                return null;
            }
            first = false;
            last = newId;
            // The rows of the earlier state below this identity are gone.
            while (i < oldSize && before.id(i) < newId) {
                removed = grown(removed, removedCount);
                removed[removedCount++] = i++;
            }
            if (i < oldSize && before.id(i) == newId) {
                if (before.row(i) != now.row(j)) {
                    removed = grown(removed, removedCount);
                    removed[removedCount++] = i;
                    added = grown(added, addedCount);
                    added[addedCount++] = j;
                }
                i++;
            } else {
                added = grown(added, addedCount);
                added[addedCount++] = j;
            }
            j++;
        }
        while (i < oldSize) {
            removed = grown(removed, removedCount);
            removed[removedCount++] = i++;
        }
        return new TableRowsDiff(Arrays.copyOf(removed, removedCount), Arrays.copyOf(added, addedCount));
    }

    private static int[] grown(final int[] held, final int used) {
        return used < held.length ? held : Arrays.copyOf(held, held.length + (held.length >> 1) + 16);
    }

    /** The positions, in the earlier state and rising, of the rows the later state no longer holds. */
    public int[] removed() {
        return removed;
    }

    /** The positions, in the later state and rising, of the rows the earlier state did not hold. */
    public int[] added() {
        return added;
    }

    /** Whether the two states hold the same rows. */
    public boolean isEmpty() {
        return removed.length == 0 && added.length == 0;
    }
}
