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

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The rows a scan read, as the list every stage reads them from, which also knows the statistics of the chunks they
 * were stored in: a filter on a clustering key asks each chunk's least and greatest value before it reads the
 * chunk's rows (see {@link ChunkBounds}). The list is the reader's own, as a scan's always was, and holds every row
 * in the stored order whatever a filter goes on to skip.
 *
 * <p>The statistics describe the rows as they were scanned. The moment the list is changed - a row added, removed,
 * replaced or moved, by any way a list offers - it answers no statistics any more, so no reader can be told about a
 * chunk that is no longer the rows at its positions.
 */
public final class ScannedRows extends ArrayList<Row> implements ChunkDescribed {

    /** The rows of a chunk: a chunk is the rows at this many consecutive positions, the last one maybe fewer. */
    public static final int CHUNK_ROWS = ChunkedList.CHUNK;

    private static final long serialVersionUID = 1L;

    private transient ChunkBoundsSource source;
    private int described;
    private int[] columns;
    private int stamp;
    private boolean rewritten;

    /**
     * A list to fill with a scan's rows, then {@link #describedBy described}.
     *
     * @param capacity how many rows it will take
     */
    public ScannedRows(final int capacity) {
        super(capacity);
    }

    /**
     * The rows of a list, in its order.
     *
     * @param rows the rows
     */
    public ScannedRows(final Collection<Row> rows) {
        super(rows);
    }

    /**
     * Says which stored chunks the rows now in the list are, position by position.
     *
     * @param chunks    what knows the chunks' statistics
     * @param rowsKnown how many rows, from the first on, are the rows of those chunks at the same positions; the
     *                  rows after them were written since the chunks were taken and have no statistics
     * @param ofColumns the positions of the columns statistics are kept of
     * @return this list
     */
    public ScannedRows describedBy(final ChunkBoundsSource chunks, final int rowsKnown, final int[] ofColumns) {
        this.source = chunks;
        this.described = Math.min(rowsKnown, size());
        this.columns = ofColumns.clone();
        this.stamp = modCount;
        this.rewritten = false;
        return this;
    }

    /** Whether the list is the scan's rows unchanged, every one of them standing in a chunk that is known. */
    private boolean isWhole() {
        return source != null && !rewritten && modCount == stamp && described == size();
    }

    @Override
    public List<Object> keptBounds(final int column) {
        return isWhole() ? source.columnBounds(column) : null;
    }

    @Override
    public void keepBounds(final int column, final List<Object> leastAndGreatest) {
        if (isWhole()) {
            source.keepColumnBounds(column, leastAndGreatest);
        }
    }

    /**
     * The rows as another reader's list, which knows what this one knows of their chunks and forgets it when it is
     * changed itself.
     *
     * @return the list
     */
    ScannedRows another() {
        final ScannedRows same = new ScannedRows(this);
        return source == null || rewritten || modCount != stamp ? same : same.describedBy(source, described, columns);
    }

    @Override
    public int chunks() {
        return (size() + CHUNK_ROWS - 1) / CHUNK_ROWS;
    }

    @Override
    public boolean describes(final int column) {
        if (source == null || rewritten || modCount != stamp || columns == null) {
            return false;
        }
        for (final int known : columns) {
            if (known == column) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * <p>None describe a chunk where the list was changed, the rows were written after the chunks were taken, or
     * no statistics are kept of the column.
     */
    @Override
    public ChunkBounds bounds(final int chunk, final int column) {
        if (chunk < 0 || !describes(column)) {
            return null;
        }
        final long end = Math.min((long) size(), ((long) chunk + 1) * CHUNK_ROWS);
        if ((long) chunk * CHUNK_ROWS >= end || end > described) {
            return null;
        }
        return source.boundsOf(chunk, column);
    }

    @Override
    public Row set(final int index, final Row element) {
        rewritten = true;
        return super.set(index, element);
    }

    @Override
    public List<Row> subList(final int fromIndex, final int toIndex) {
        // A view writes through to the rows without this list hearing of it.
        rewritten = true;
        return super.subList(fromIndex, toIndex);
    }
}
