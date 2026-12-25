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
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Rows a reader is handed each made when it is first read: whatever reads every row finds every row, each the same
 * object however often it is read, as in a list filled with them beforehand, and for a row nobody reads - one of a
 * chunk a filter skips (see {@link ChunkDescribed}) - none is made.
 *
 * <p>It is a list like any other: a row may be replaced, added or removed. The first such change makes it a
 * plain list of its rows, every one made then, and ends its statistics.
 */
abstract class RowsMadeOnRead extends AbstractList<Row> implements RandomAccess, ChunkDescribed {

    private final AtomicReferenceArray<Row> rows;
    /** The rows once the list was changed: all of them, in a list of its own; null until then. */
    private ArrayList<Row> own;

    RowsMadeOnRead(final int size) {
        this.rows = new AtomicReferenceArray<Row>(size);
    }

    /** Makes the row at a position, the reader's own. */
    abstract Row made(int index);

    /** Whether the list is still the rows it was made for. */
    final boolean isUnchanged() {
        return own == null;
    }

    @Override
    public Row get(final int index) {
        if (own != null) {
            return own.get(index);
        }
        final Row held = rows.get(index);
        if (held != null) {
            return held;
        }
        final Row made = made(index);
        // Two readers may come to a row at once: one row is the row for both.
        return rows.compareAndSet(index, null, made) ? made : rows.get(index);
    }

    @Override
    public int size() {
        return own != null ? own.size() : rows.length();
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

    /** The list's own rows, from the first change on: every row made, as each would have been when read. */
    private ArrayList<Row> changed() {
        if (own == null) {
            final int size = rows.length();
            final ArrayList<Row> all = new ArrayList<Row>(size);
            for (int i = 0; i < size; i++) {
                all.add(get(i));
            }
            own = all;
        }
        return own;
    }

    /**
     * How many rows have been made so far.
     *
     * @return the count; every row once the list was changed
     */
    public int copied() {
        if (own != null) {
            return own.size();
        }
        int count = 0;
        for (int i = 0; i < rows.length(); i++) {
            if (rows.get(i) != null) {
                count++;
            }
        }
        return count;
    }

    @Override
    public int chunks() {
        return (size() + ScannedRows.CHUNK_ROWS - 1) / ScannedRows.CHUNK_ROWS;
    }
}
