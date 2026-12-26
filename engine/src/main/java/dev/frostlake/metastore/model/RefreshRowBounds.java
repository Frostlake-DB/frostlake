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
package dev.frostlake.metastore.model;

import dev.frostlake.storage.ChunkBounds;
import dev.frostlake.storage.ChunkBoundsDraft;
import dev.frostlake.storage.ChunkBoundsSource;
import dev.frostlake.storage.ScannedRows;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The statistics of the rows one refresh of a dynamic table left, chunk by chunk: the rows at each
 * {@link ScannedRows#CHUNK_ROWS} consecutive positions are a chunk, and a scan that filters on a clustering key
 * asks each chunk's least and greatest value of it (see {@link ChunkBounds}). A refresh's rows never change once it
 * is kept, so a column's statistics are drawn in one pass the first time a scan asks for them and hold for as long
 * as the refresh does; a refresh that found nothing new keeps the rows, and these, of the one before it.
 */
final class RefreshRowBounds implements ChunkBoundsSource {

    private static final int UNREAD = -2;
    private static final int MIXED = -1;
    private static final AtomicLong WIDTHS_READ = new AtomicLong();

    private final List<List<Object>> rows;
    /** How wide every row is, {@link #MIXED} where they differ, {@link #UNREAD} until it is asked. */
    private volatile int width = UNREAD;
    private final Map<Integer, ChunkBounds[]> byColumn = new ConcurrentHashMap<Integer, ChunkBounds[]>();

    /** Each column's least and greatest value over all the rows, as far as a statement asked for them. */
    private final Map<Integer, List<Object>> wholeColumns = new ConcurrentHashMap<Integer, List<Object>>();

    RefreshRowBounds(final List<List<Object>> rows) {
        this.rows = rows;
    }

    @Override
    public ChunkBounds boundsOf(final int chunk, final int column) {
        final Integer key = Integer.valueOf(column);
        ChunkBounds[] drawn = byColumn.get(key);
        if (drawn == null) {
            // Two readers may draw at once: either's statistics are the rows', and one is kept.
            drawn = draw(column);
            byColumn.put(key, drawn);
        }
        return drawn[chunk];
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
     * How wide the rows are: read from every row the first time it is asked, and kept, as the rows never change.
     *
     * @return the number of cells every row holds, or -1 where the rows are not all of one width or there is none
     */
    int width() {
        int known = width;
        if (known == UNREAD) {
            known = rows.isEmpty() ? MIXED : rows.get(0).size();
            for (final List<Object> row : rows) {
                if (row.size() != known) {
                    known = MIXED;
                    break;
                }
            }
            WIDTHS_READ.incrementAndGet();
            // Two readers may read at once: both read the same rows.
            width = known;
        }
        return known;
    }

    /**
     * How many times the rows of a refresh were read for their width since the engine's classes were loaded.
     *
     * @return the count
     */
    static long widthsRead() {
        return WIDTHS_READ.get();
    }

    /** Whether a column's statistics have been drawn. */
    boolean knows(final int column) {
        return byColumn.containsKey(Integer.valueOf(column));
    }

    private ChunkBounds[] draw(final int column) {
        final int size = rows.size();
        final ChunkBounds[] drawn = new ChunkBounds[(size + ScannedRows.CHUNK_ROWS - 1) / ScannedRows.CHUNK_ROWS];
        for (int chunk = 0; chunk < drawn.length; chunk++) {
            final ChunkBoundsDraft draft = new ChunkBoundsDraft(column);
            final int end = Math.min(size, (chunk + 1) * ScannedRows.CHUNK_ROWS);
            for (int at = chunk * ScannedRows.CHUNK_ROWS; at < end; at++) {
                final List<Object> row = rows.get(at);
                draft.add(column < row.size() ? row.get(column) : null);
            }
            drawn[chunk] = draft.drawn();
        }
        return drawn;
    }
}
