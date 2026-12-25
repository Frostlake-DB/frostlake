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

import java.util.List;

/**
 * A table's rows as they stood at one moment, with each row's identity beside it: lists that never change, sharing
 * with the lists taken before them what no write touched since (see {@link ChunkedList}). A reader that keeps one
 * can tell later which rows came, went or were rewritten ({@link TableRowsDiff#between}) without having copied a row.
 */
public final class TableRowsState {

    private final TableStorage storage;
    private final ChunkedList<Row> rows;
    private final ChunkedIds ids;

    TableRowsState(final TableStorage storage, final ChunkedList<Row> rows, final ChunkedIds ids) {
        this.storage = storage;
        this.rows = rows;
        this.ids = ids;
    }

    /** Whether these are rows of the given storage: a table replaced since is another storage. */
    public boolean isOf(final TableStorage other) {
        return storage == other;
    }

    /** How many rows the table held. */
    public int size() {
        return rows.size();
    }

    /**
     * The row at a position.
     *
     * @param index the position
     * @return the row, which nothing changes
     */
    public Row row(final int index) {
        return rows.get(index);
    }

    /**
     * The identity of the row at a position.
     *
     * @param index the position
     * @return the identity
     */
    public long id(final int index) {
        return ids.getLong(index);
    }

    /** The rows, in the table's order: a list that never changes. */
    public List<Row> rows() {
        return rows;
    }

    /** The rows' identities, index-aligned with {@link #rows}: a list that never changes. */
    public List<Long> ids() {
        return ids;
    }

    /**
     * Whether the identities rise from one position to the next, as they do in a table whose rows were only ever
     * appended, rewritten in place or removed: the order {@link #positionOf} and {@link TableRowsDiff} rely on.
     *
     * @return whether every identity is greater than the one before it
     */
    public boolean idsRise() {
        long last = Long.MIN_VALUE;
        final int size = ids.size();
        for (int i = 0; i < size; i++) {
            final long id = ids.getLong(i);
            if (i > 0 && id <= last) {
                return false;
            }
            last = id;
        }
        return true;
    }

    /**
     * Where the row of an identity stands, in a state whose identities rise.
     *
     * @param id the identity
     * @return the position, or -1 when the state holds no such row
     */
    public int positionOf(final long id) {
        int low = 0;
        int high = ids.size() - 1;
        while (low <= high) {
            final int mid = (low + high) >>> 1;
            final long at = ids.getLong(mid);
            if (at < id) {
                low = mid + 1;
            } else if (at > id) {
                high = mid - 1;
            } else {
                return mid;
            }
        }
        return -1;
    }

    /** Whether the full chunk that begins at a position holds the same rows, with the same identities, in both. */
    boolean sharesChunk(final int chunk, final TableRowsState other) {
        return rows.sharesChunk(chunk, other.rows) && ids.sharesChunk(chunk, other.ids);
    }

    /** How many rows, from the first on, this state keeps in the very chunks another keeps them in. */
    int leadingSharedWith(final TableRowsState other) {
        return Math.min(rows.leadingSharedWith(other.rows), ids.leadingSharedWith(other.ids));
    }
}
