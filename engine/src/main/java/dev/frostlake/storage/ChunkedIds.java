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

import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;

/**
 * A table's row identities as they stood when a snapshot was taken: a list that never changes, kept in chunks the
 * list taken before it may share, as {@link ChunkedList} keeps the rows. A chunk holds numbers, not objects: each
 * identity's distance from the chunk's base in four bytes, or the identities whole where they lie too far apart.
 */
public final class ChunkedIds extends AbstractList<Long> implements RandomAccess {

    private static final int SHIFT = 10;
    /** The elements of a full chunk. */
    static final int CHUNK = 1 << SHIFT;
    private static final int MASK = CHUNK - 1;

    /** Each chunk: an {@code int[]} of distances from its base, or a {@code long[]} of whole identities. */
    private final Object[] chunks;
    /** What each {@code int[]} chunk's distances are from. */
    private final long[] bases;
    private final int size;

    private ChunkedIds(final Object[] chunks, final long[] bases, final int size) {
        this.chunks = chunks;
        this.bases = bases;
        this.size = size;
    }

    /**
     * The identities as they stand now, sharing with the list taken before them what has not changed since.
     *
     * @param live        the identities
     * @param before      the list taken when {@code live} was last marked unchanged, or null for none
     * @param changedFrom the lowest position changed since then ({@link TrackedIds#takeChangedFrom})
     * @return the list, which is {@code before} itself where nothing changed
     */
    static ChunkedIds of(final TrackedIds live, final ChunkedIds before, final int changedFrom) {
        final int size = live.size();
        if (before != null && changedFrom == TrackedList.UNCHANGED && before.size == size) {
            return before;
        }
        final int count = (size + MASK) >>> SHIFT;
        final Object[] chunks = new Object[count];
        final long[] bases = new long[count];
        final int shared = before == null ? 0 : Math.min(Math.min(changedFrom, before.size), size) >>> SHIFT;
        if (shared > 0) {
            System.arraycopy(before.chunks, 0, chunks, 0, shared);
            System.arraycopy(before.bases, 0, bases, 0, shared);
        }
        for (int chunk = shared; chunk < count; chunk++) {
            final int from = chunk << SHIFT;
            chunks[chunk] = live.copyOf(from, Math.min(size, from + CHUNK));
            bases[chunk] = live.base();
        }
        return new ChunkedIds(chunks, bases, size);
    }

    /**
     * The identities a list holds, as a list that never changes.
     *
     * @param ids the identities
     * @return the list
     */
    static ChunkedIds copyOf(final List<Long> ids) {
        final TrackedIds held = new TrackedIds();
        for (final Long id : ids) {
            held.addLong(id.longValue());
        }
        return of(held, null, TrackedList.UNCHANGED);
    }

    /**
     * The identity at a position.
     *
     * @param index the position
     * @return the identity
     */
    public long getLong(final int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " of a list of " + size);
        }
        final Object chunk = chunks[index >>> SHIFT];
        return chunk instanceof int[] ? bases[index >>> SHIFT] + ((int[]) chunk)[index & MASK]
            : ((long[]) chunk)[index & MASK];
    }

    @Override
    public Long get(final int index) {
        return Long.valueOf(getLong(index));
    }

    @Override
    public int size() {
        return size;
    }

    /**
     * How many identities, from the first on, this list keeps in the very chunks another list keeps them in.
     *
     * @param other another list of the same table's identities
     * @return the count, a whole number of chunks
     */
    int leadingSharedWith(final ChunkedIds other) {
        int shared = 0;
        while (shared < chunks.length && shared < other.chunks.length && chunks[shared] == other.chunks[shared]
                && bases[shared] == other.bases[shared] && (shared + 1) << SHIFT <= size
                && (shared + 1) << SHIFT <= other.size) {
            shared++;
        }
        return shared << SHIFT;
    }

    /** Whether a full chunk of this list is the very chunk another list keeps at its place. */
    boolean sharesChunk(final int chunk, final ChunkedIds other) {
        return chunk < chunks.length && chunk < other.chunks.length && chunks[chunk] == other.chunks[chunk]
            && bases[chunk] == other.bases[chunk] && (chunk + 1) << SHIFT <= size && (chunk + 1) << SHIFT <= other.size;
    }

    /** How many of this list's chunks are the very chunks of another list. */
    int chunksSharedWith(final ChunkedIds other) {
        int shared = 0;
        for (int i = 0; i < chunks.length && i < other.chunks.length; i++) {
            if (chunks[i] == other.chunks[i]) {
                shared++;
            }
        }
        return shared;
    }
}
