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
     * The identities a list holds, in the chunks of another list wherever both hold the same ones at the same places.
     *
     * @param ids    the identities
     * @param before the list to share with, or null for none
     * @return the list, which never changes
     */
    static ChunkedIds sharing(final List<Long> ids, final ChunkedIds before) {
        final ChunkedIds held = copyOf(ids);
        for (int chunk = 0; before != null && chunk < held.chunks.length && chunk < before.chunks.length; chunk++) {
            final int from = chunk << SHIFT;
            final int until = Math.min(held.size, from + CHUNK);
            boolean same = until == Math.min(before.size, from + CHUNK);
            for (int i = from; same && i < until; i++) {
                same = held.getLong(i) == before.getLong(i);
            }
            if (same) {
                held.chunks[chunk] = before.chunks[chunk];
                held.bases[chunk] = before.bases[chunk];
            }
        }
        return held;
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

    /**
     * The identities of given chunks, all full but the last, in the chunks of another list where both hold the same.
     *
     * @param held   each chunk's identities
     * @param before the list to share with, or null for none
     * @return the list, which never changes
     */
    static ChunkedIds ofChunks(final long[][] held, final ChunkedIds before) {
        final Object[] chunks = new Object[held.length];
        final long[] bases = new long[held.length];
        int size = 0;
        for (int chunk = 0; chunk < held.length; chunk++) {
            final long[] ids = held[chunk];
            size += ids.length;
            boolean same = before != null && chunk < before.chunks.length
                && Math.min(before.size - (chunk << SHIFT), CHUNK) == ids.length;
            for (int i = 0; same && i < ids.length; i++) {
                same = before.getLong((chunk << SHIFT) + i) == ids[i];
            }
            if (same) {
                chunks[chunk] = before.chunks[chunk];
                bases[chunk] = before.bases[chunk];
                continue;
            }
            final TrackedIds each = new TrackedIds();
            for (final long id : ids) {
                each.addLong(id);
            }
            chunks[chunk] = each.copyOf(0, ids.length);
            bases[chunk] = each.base();
        }
        return new ChunkedIds(chunks, bases, size);
    }

    /**
     * Whether a chunk of this list holds the identities a chunk of another does.
     *
     * @param chunk this list's chunk
     * @param other the other list
     * @param at    its chunk
     * @return whether they are the same, one for one
     */
    boolean sameIn(final int chunk, final ChunkedIds other, final int at) {
        final int length = Math.min(size - (chunk << SHIFT), CHUNK);
        if (length != Math.min(other.size - (at << SHIFT), CHUNK)) {
            return false;
        }
        if (chunks[chunk] == other.chunks[at] && bases[chunk] == other.bases[at]) {
            return true;
        }
        for (int i = 0; i < length; i++) {
            if (getLong((chunk << SHIFT) + i) != other.getLong((at << SHIFT) + i)) {
                return false;
            }
        }
        return true;
    }

    /** Whether each identity is greater than the one before it. */
    boolean rise() {
        for (int i = 1; i < size; i++) {
            if (getLong(i) <= getLong(i - 1)) {
                return false;
            }
        }
        return true;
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
