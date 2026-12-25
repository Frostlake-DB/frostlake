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
import java.util.ArrayList;
import java.util.List;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The rows a scan read from rows that are kept as lists of values and never change - a dynamic table's, as a
 * refresh left them - each handed out as the reader's own copy, made when the row is first read. A filter that
 * skips chunks of the scan by their statistics (see {@link ChunkDescribed}) reads the rows of the chunks it does
 * not skip, and the rows of the others are never copied; whatever reads every row finds every row, each the same
 * object however often it is read, as in a list filled with the copies beforehand.
 *
 * <p>It is a list like any other: a row may be replaced, added or removed. The first such change makes it a
 * plain list of its rows, every one copied then, and ends its statistics.
 */
public final class RowsCopiedOnRead extends AbstractList<Row> implements RandomAccess, ChunkDescribed {

    // The rows this thread's reads have copied so far (see rowsCopied).
    private static final ThreadLocal<long[]> ROWS_COPIED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final List<List<Object>> stored;
    private final AtomicReferenceArray<Row> copies;
    private final ChunkBoundsSource source;
    private final int[] columns;
    /** The rows once the list was changed: all of them, in a list of its own; null until then. */
    private ArrayList<Row> own;

    /**
     * @param stored  the rows as they are kept, each as its values; nothing changes them
     * @param source  what knows the statistics of the chunks those rows lie in, position by position
     * @param columns the positions of the columns statistics are kept of
     */
    public RowsCopiedOnRead(final List<List<Object>> stored, final ChunkBoundsSource source, final int[] columns) {
        this.stored = stored;
        this.copies = new AtomicReferenceArray<Row>(stored.size());
        this.source = source;
        this.columns = columns.clone();
    }

    @Override
    public Row get(final int index) {
        if (own != null) {
            return own.get(index);
        }
        final Row held = copies.get(index);
        if (held != null) {
            return held;
        }
        // The row's own array of the stored values: the stored list is read, never kept.
        final Row copy = Row.of(stored.get(index));
        ROWS_COPIED.get()[0]++;
        // Two readers may come to a row at once: one copy is the row for both.
        return copies.compareAndSet(index, null, copy) ? copy : copies.get(index);
    }

    @Override
    public int size() {
        return own != null ? own.size() : stored.size();
    }

    @Override
    public Row set(final int index, final Row element) {
        return changed().set(index, element);
    }

    @Override
    public void add(final int index, final Row element) {
        changed().add(index, element);
        modCount++;
    }

    @Override
    public Row remove(final int index) {
        final Row removed = changed().remove(index);
        modCount++;
        return removed;
    }

    @Override
    public void clear() {
        own = new ArrayList<Row>();
        modCount++;
    }

    /** The list's own rows, from the first change on: every row copied, as each would have been when read. */
    private ArrayList<Row> changed() {
        if (own == null) {
            final int size = stored.size();
            final ArrayList<Row> all = new ArrayList<Row>(size);
            for (int i = 0; i < size; i++) {
                all.add(get(i));
            }
            own = all;
        }
        return own;
    }

    /**
     * How many rows the reads run by this thread have copied out of such lists so far: the rows a filter read of
     * the chunks it did not skip, and every row of a list something else read whole.
     *
     * @return the count
     */
    public static long rowsCopied() {
        return ROWS_COPIED.get()[0];
    }

    /**
     * How many rows have been copied so far.
     *
     * @return the count; every row once the list was changed
     */
    public int copied() {
        if (own != null) {
            return own.size();
        }
        int count = 0;
        for (int i = 0; i < copies.length(); i++) {
            if (copies.get(i) != null) {
                count++;
            }
        }
        return count;
    }

    @Override
    public int chunks() {
        return (size() + ScannedRows.CHUNK_ROWS - 1) / ScannedRows.CHUNK_ROWS;
    }

    @Override
    public boolean describes(final int column) {
        if (own != null) {
            return false;
        }
        for (final int known : columns) {
            if (known == column) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ChunkBounds bounds(final int chunk, final int column) {
        if (chunk < 0 || chunk >= chunks() || !describes(column)) {
            return null;
        }
        return source.boundsOf(chunk, column);
    }
}
