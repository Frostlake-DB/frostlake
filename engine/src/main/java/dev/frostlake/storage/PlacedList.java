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

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A list of rows whose places on the disk are known, asked one row after the other: the rows of a later state of the
 * same table stand mostly in the same order, so the next one is found where the last one was, or behind it by its
 * identity.
 */
final class PlacedList {

    private static final long NONE = -1L;

    private final ChunkedList<Row> rows;
    private final ChunkedIds ids;
    private final WrittenChunk[] chunks;
    private int next;
    private int spread = -1;
    private long[] places;
    private Boolean rises;
    private Map<Row, Integer> positions;

    PlacedList(final ChunkedList<Row> rows, final ChunkedIds ids, final WrittenChunk[] chunks) {
        this.rows = rows;
        this.ids = ids;
        this.chunks = chunks;
    }

    static ChunkedIds identities(final List<Long> ids) {
        return ids instanceof ChunkedIds ? (ChunkedIds) ids : ChunkedIds.copyOf(ids);
    }

    ChunkedList<Row> rows() {
        return rows;
    }

    ChunkedIds ids() {
        return ids;
    }

    int runsOfAChunk() {
        long runs = 0;
        for (final WrittenChunk chunk : chunks) {
            runs += chunk.runs().length / 2;
        }
        return chunks.length == 0 ? 0 : (int) (runs / chunks.length);
    }

    /** Begins at the first row again: another list is looked up. */
    void rewind() {
        next = 0;
    }

    /**
     * Where a row lies.
     *
     * @param row the row
     * @param id  its identity
     * @return its place, or a negative number where the list does not hold it under that identity
     */
    long placeOf(final Row row, final long id) {
        int at = next;
        if (at >= rows.size() || rows.get(at) != row || ids.getLong(at) != id) {
            at = positionOf(row, id);
            if (at < 0) {
                return NONE;
            }
        }
        next = at + 1;
        final int chunk = at / ChunkedList.CHUNK;
        if (chunk != spread) {
            places = chunks[chunk].places();
            spread = chunk;
        }
        return places[at % ChunkedList.CHUNK];
    }

    private int positionOf(final Row row, final long id) {
        final int size = rows.size();
        if (size == 0) {
            return -1;
        }
        if (rises == null) {
            rises = Boolean.valueOf(ids.rise());
        }
        if (rises.booleanValue()) {
            if (id > ids.getLong(size - 1)) {
                return -1;
            }
            final int at = Collections.binarySearch(ids, Long.valueOf(id));
            return at >= 0 && rows.get(at) == row ? at : -1;
        }
        if (positions == null) {
            positions = new IdentityHashMap<Row, Integer>(size * 2);
            for (int i = 0; i < size; i++) {
                positions.put(rows.get(i), Integer.valueOf(i));
            }
        }
        final Integer at = positions.get(row);
        return at != null && ids.getLong(at.intValue()) == id ? at.intValue() : -1;
    }

    /** Lets go what the look-up made for itself: the list is kept until the next checkpoint. */
    void rest() {
        rewind();
        spread = -1;
        places = null;
        positions = null;
    }
}
