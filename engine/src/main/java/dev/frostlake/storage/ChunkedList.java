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
import java.util.RandomAccess;

/**
 * A list that never changes, kept in chunks that the list taken before it may share. A table's time-travel window
 * holds one such list of its rows for each statement that wrote it; where a statement left the rows below some
 * position as they were, its list shares every full chunk below that position with the list before it and copies
 * only the rest, so a one-row INSERT into a large table copies one chunk and the references to the others, and
 * the window holds the unchanged part of the table once.
 *
 * @param <T> what the list holds
 */
public final class ChunkedList<T> extends AbstractList<T> implements RandomAccess {

    private static final int SHIFT = 10;
    /** The elements of a full chunk. */
    static final int CHUNK = 1 << SHIFT;
    private static final int MASK = CHUNK - 1;

    private final Object[][] chunks;
    private final int size;
    private final int copied;

    private ChunkedList(final Object[][] chunks, final int size, final int copied) {
        this.chunks = chunks;
        this.size = size;
        this.copied = copied;
    }

    /**
     * The list as it stands now, sharing with the list taken before it what has not changed since.
     *
     * @param live        the list
     * @param before      the list taken when {@code live} was last marked unchanged, or null for none
     * @param changedFrom the lowest position changed since then ({@link TrackedList#takeChangedFrom})
     * @param <T>         what the list holds
     * @return the list, which is {@code before} itself where nothing changed
     */
    static <T> ChunkedList<T> of(final TrackedList<T> live, final ChunkedList<T> before, final int changedFrom) {
        final int size = live.size();
        if (before != null && changedFrom == TrackedList.UNCHANGED && before.size == size) {
            return before;
        }
        final int count = (size + MASK) >>> SHIFT;
        final Object[][] chunks = new Object[count][];
        final int shared = before == null ? 0 : Math.min(Math.min(changedFrom, before.size), size) >>> SHIFT;
        if (shared > 0) {
            System.arraycopy(before.chunks, 0, chunks, 0, shared);
        }
        for (int chunk = shared; chunk < count; chunk++) {
            final int from = chunk << SHIFT;
            chunks[chunk] = live.copyOf(from, Math.min(size, from + CHUNK));
        }
        return new ChunkedList<T>(chunks, size, Math.max(0, size - (shared << SHIFT)));
    }

    /**
     * How many elements this list copied rather than shared with the list taken before it.
     *
     * @return the count
     */
    int copied() {
        return copied;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T get(final int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " of a list of " + size);
        }
        return (T) chunks[index >>> SHIFT][index & MASK];
    }

    @Override
    public int size() {
        return size;
    }

    /** How many of this list's chunks are the very chunks of another list. */
    int chunksSharedWith(final ChunkedList<T> other) {
        int shared = 0;
        for (int i = 0; i < chunks.length && i < other.chunks.length; i++) {
            if (chunks[i] == other.chunks[i]) {
                shared++;
            }
        }
        return shared;
    }
}
