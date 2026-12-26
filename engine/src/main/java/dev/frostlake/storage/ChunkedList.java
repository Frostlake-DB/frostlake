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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * A list that never changes, kept in chunks that the list taken before it may share. A table's time-travel window
 * holds one such list of its rows for each statement that wrote it; where a statement left the rows below some
 * position as they were, its list shares every full chunk below that position with the list before it and copies
 * only the rest, so a one-row INSERT into a large table copies one chunk and the references to the others, and
 * the window holds the unchanged part of the table once.
 *
 * <p>A chunk never changes, so what is drawn from it once holds for as long as it is kept: a list of rows keeps
 * beside each chunk the statistics a scan asked of it ({@link #boundsOf}), and hands them on with the chunk to the
 * list taken after it. A chunk a write touched is a new chunk, with none.
 *
 * @param <T> what the list holds
 */
public final class ChunkedList<T> extends AbstractList<T> implements RandomAccess, ChunkBoundsSource {

    private static final int SHIFT = 10;
    /** The elements of a full chunk. */
    static final int CHUNK = 1 << SHIFT;
    private static final int MASK = CHUNK - 1;
    /** The facts a chunk keeps its part of. */
    private static final int PARTS_OF_A_CHUNK = 64;

    private final Object[][] chunks;
    /** Beside each chunk, the statistics drawn from it so far, one for each column asked; null where none. */
    private final AtomicReferenceArray<ChunkBounds[]> bounds;
    /**
     * Beside each chunk, its parts of the facts asked of the table so far (see {@link #partOf}): what was asked and
     * the part, in turn; null where none.
     */
    private final AtomicReferenceArray<Object[]> parts;
    private final int size;
    private final int copied;
    /** Each column's least and greatest value over all the rows, as far as a statement read them. */
    private final Map<Integer, List<Object>> wholeColumns = new ConcurrentHashMap<Integer, List<Object>>(4);

    private ChunkedList(final Object[][] chunks, final AtomicReferenceArray<ChunkBounds[]> bounds,
                        final AtomicReferenceArray<Object[]> parts, final int size, final int copied) {
        this.chunks = chunks;
        this.bounds = bounds;
        this.parts = parts;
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
        final AtomicReferenceArray<ChunkBounds[]> bounds = new AtomicReferenceArray<ChunkBounds[]>(count);
        final AtomicReferenceArray<Object[]> parts = new AtomicReferenceArray<Object[]>(count);
        // The chunks below the first change, and past it every full one in which nothing was replaced or moved.
        final int full = before == null ? 0 : Math.min(before.size, size) >>> SHIFT;
        int copied = 0;
        for (int chunk = 0; chunk < count; chunk++) {
            if (chunk < shared || chunk < full && live.stood(chunk)) {
                chunks[chunk] = before.chunks[chunk];
                final ChunkBounds[] known = before.bounds.get(chunk);
                if (known != null) {
                    bounds.set(chunk, known);
                }
                final Object[] told = before.parts.get(chunk);
                if (told != null) {
                    parts.set(chunk, told);
                }
            } else {
                final int from = chunk << SHIFT;
                chunks[chunk] = live.copyOf(from, Math.min(size, from + CHUNK));
                copied += chunks[chunk].length;
            }
        }
        return new ChunkedList<T>(chunks, bounds, parts, size, copied);
    }

    @Override
    public List<Object> columnBounds(final int column) {
        return wholeColumns.get(Integer.valueOf(column));
    }

    @Override
    public void keepColumnBounds(final int column, final List<Object> leastAndGreatest) {
        wholeColumns.put(Integer.valueOf(column), leastAndGreatest);
    }

    /**
     * {@inheritDoc}
     *
     * <p>For a list of rows: drawn from the chunk's rows the first time a column is asked for, and kept beside the
     * chunk, which a later list that shares the chunk then knows too.
     */
    @Override
    public ChunkBounds boundsOf(final int chunk, final int column) {
        final ChunkBounds[] known = bounds.get(chunk);
        if (known != null) {
            for (final ChunkBounds held : known) {
                if (held.column() == column) {
                    return held;
                }
            }
        }
        final ChunkBoundsDraft draft = new ChunkBoundsDraft(column);
        for (final Object element : chunks[chunk]) {
            final Row row = (Row) element;
            draft.add(column < row.size() ? row.getValue(column) : null);
        }
        final ChunkBounds drawn = draft.drawn();
        final ChunkBounds[] grown = new ChunkBounds[known == null ? 1 : known.length + 1];
        if (known != null) {
            System.arraycopy(known, 0, grown, 0, known.length);
        }
        grown[grown.length - 1] = drawn;
        // Two readers may draw the same chunk at once: either's statistics are the chunk's, and one is kept.
        bounds.compareAndSet(chunk, known, grown);
        return drawn;
    }

    /** One chunk, which nothing changes. */
    Object[] chunk(final int chunk) {
        return chunks[chunk];
    }

    /** How many chunks the list is kept in. */
    int chunkCount() {
        return chunks.length;
    }

    /**
     * One chunk's part of a fact asked of a table's rows (see {@link ChunkedFactReader}): read from the chunk's
     * rows the first time it is asked for, and kept beside the chunk, which a later list that shares the chunk
     * then knows too. A chunk keeps the parts of {@link #PARTS_OF_A_CHUNK} facts and starts afresh with the next.
     *
     * @param chunk  the chunk's number
     * @param asked  what is asked, the same text for the same question
     * @param reader reads the part
     * @param read   counts the rows read for it, in its first cell
     * @param <P>    the part
     * @return the part
     */
    @SuppressWarnings("unchecked")
    <P> P partOf(final int chunk, final String asked, final ChunkedFactReader<P, ?> reader, final long[] read) {
        final Object[] told = parts.get(chunk);
        if (told != null) {
            for (int i = 0; i < told.length; i += 2) {
                if (asked.equals(told[i])) {
                    return (P) told[i + 1];
                }
            }
        }
        final Object[] rows = chunks[chunk];
        read[0] += rows.length;
        final P part = reader.part((List<Row>) (List<?>) Arrays.asList(rows));
        final Object[] grown;
        if (told == null || told.length >= 2 * PARTS_OF_A_CHUNK) {
            grown = new Object[] {asked, part};
        } else {
            grown = Arrays.copyOf(told, told.length + 2);
            grown[told.length] = asked;
            grown[told.length + 1] = part;
        }
        // Two readers may read the same part at once: either's is the chunk's, and one is kept.
        parts.compareAndSet(chunk, told, grown);
        return part;
    }

    /**
     * How many of this list's chunks keep statistics of a column.
     *
     * @param column the column's position in a row
     * @return the count
     */
    int chunksBounded(final int column) {
        int count = 0;
        for (int chunk = 0; chunk < chunks.length; chunk++) {
            final ChunkBounds[] known = bounds.get(chunk);
            if (known != null) {
                for (final ChunkBounds held : known) {
                    if (held.column() == column) {
                        count++;
                        break;
                    }
                }
            }
        }
        return count;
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

    /**
     * How many elements, from the first on, this list keeps in the very chunks another list keeps them in: a
     * statement that left the rows below a position as they were shares every full chunk below it.
     *
     * @param other another list of the same table's rows
     * @return the count, a whole number of chunks
     */
    int leadingSharedWith(final ChunkedList<T> other) {
        int shared = 0;
        while (shared < chunks.length && shared < other.chunks.length && chunks[shared] == other.chunks[shared]
                && chunks[shared].length == CHUNK) {
            shared++;
        }
        return shared << SHIFT;
    }

    /**
     * A list of given elements that keeps the chunks of another wherever both hold the very same elements at the same
     * places: what a table's time-travel window shares again once it was read back from a disk.
     *
     * @param elements the elements
     * @param before   the list to share with, or null for none
     * @param <T>      what the list holds
     * @return the list
     */
    static <T> ChunkedList<T> sharing(final List<T> elements, final ChunkedList<T> before) {
        final int size = elements.size();
        final int count = (size + MASK) >>> SHIFT;
        final Object[][] chunks = new Object[count][];
        int copied = 0;
        for (int chunk = 0; chunk < count; chunk++) {
            final int from = chunk << SHIFT;
            final Object[] held = before != null && chunk < before.chunks.length ? before.chunks[chunk] : null;
            final int length = Math.min(CHUNK, size - from);
            boolean same = held != null && held.length == length;
            for (int i = 0; same && i < length; i++) {
                same = held[i] == elements.get(from + i);
            }
            if (same) {
                chunks[chunk] = held;
            } else {
                chunks[chunk] = elements.subList(from, from + length).toArray();
                copied += length;
            }
        }
        return new ChunkedList<T>(chunks, new AtomicReferenceArray<ChunkBounds[]>(count),
            new AtomicReferenceArray<Object[]>(count), size, copied);
    }

    /**
     * A list of given chunks, all full but the last, some of them another list's.
     *
     * @param chunks the chunks, which nothing changes from now on
     * @param before the list to tell the shared ones by, or null for none
     * @param <T>    what the list holds
     * @return the list
     */
    static <T> ChunkedList<T> ofChunks(final Object[][] chunks, final ChunkedList<T> before) {
        int size = 0;
        int copied = 0;
        for (int chunk = 0; chunk < chunks.length; chunk++) {
            size += chunks[chunk].length;
            if (before == null || chunk >= before.chunks.length || before.chunks[chunk] != chunks[chunk]) {
                copied += chunks[chunk].length;
            }
        }
        return new ChunkedList<T>(chunks, new AtomicReferenceArray<ChunkBounds[]>(chunks.length),
            new AtomicReferenceArray<Object[]>(chunks.length), size, copied);
    }

    /** Whether a full chunk of this list is the very chunk another list keeps at its place. */
    boolean sharesChunk(final int chunk, final ChunkedList<T> other) {
        return chunk < chunks.length && chunk < other.chunks.length && chunks[chunk] == other.chunks[chunk]
            && chunks[chunk].length == CHUNK;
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
