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

import dev.frostlake.metastore.model.TableStructure;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A table's lists of rows as a checkpoint kept them, made again: chunks that several points of its history shared are
 * shared again, and so are the rows. The table's own rows are stored first ({@link #store}).
 */
public final class RestoredRows {

    private final RowSource source;
    private final long[][] runs;
    private final Object[][] rows;
    private final long[][] ids;
    private final Map<Object[], WrittenChunk> chunks = new IdentityHashMap<Object[], WrittenChunk>();
    private final Map<Object[], ChunkOfIds> idsOf = new IdentityHashMap<Object[], ChunkOfIds>();
    private final Map<List<Row>, ChunkedList<Row>> lists = new IdentityHashMap<List<Row>, ChunkedList<Row>>();
    private PlacedList current;

    /**
     * @param source the rows read back
     * @param runs   each chunk's runs of places
     */
    public RestoredRows(final RowSource source, final long[][] runs) {
        this.source = source;
        this.runs = runs;
        this.rows = new Object[runs.length][];
        this.ids = new long[runs.length][];
    }

    /**
     * Stores the table's own rows, under the identities they had.
     *
     * @param storage the table's storage, which holds none yet
     * @param named   the chunks of its rows, by number
     */
    public void store(final TableStorage storage, final int[] named) {
        for (final int chunk : named) {
            for (final long place : WrittenChunk.placesOf(runs[chunk])) {
                storage.insertRestored(source.row(place), source.id(place));
            }
        }
        final TableRowsState state = storage.rowsState();
        final ChunkedList<Row> held = (ChunkedList<Row>) state.rows();
        final ChunkedIds heldIds = (ChunkedIds) state.ids();
        final WrittenChunk[] places = new WrittenChunk[named.length];
        for (int i = 0; i < named.length; i++) {
            final Object[] stored = held.chunk(i);
            places[i] = WrittenChunk.ofRuns(runs[named[i]]);
            final long[] each = places[i].places();
            for (int r = 0; r < stored.length; r++) {
                source.keep(each[r], (Row) stored[r]);
            }
            rows[named[i]] = stored;
            chunks.put(stored, places[i]);
            idsOf.put(stored, new ChunkOfIds(heldIds, i));
        }
        current = new PlacedList(held, heldIds, places);
    }

    /**
     * A point of the history as it was taken, sharing with the one before it the chunks both hold.
     *
     * @param epochMillis when it was taken
     * @param sequence    its place in the order snapshots are taken in
     * @param layout      the shape it was taken in, or null
     * @param named       the chunks of its rows, by number
     * @param asTaken     the chunks of the rows as it took them, or null where they are its rows
     * @param before      the point before it, or null
     * @return the point
     */
    public TableSnapshot point(final long epochMillis, final long sequence, final TableStructure layout,
                               final int[] named, final int[] asTaken, final TableSnapshot before) {
        final ChunkedIds rowIds = idsOf(named, before == null ? null : (ChunkedIds) before.rowIds);
        final ChunkedList<Row> held = list(named, rowIds, before == null ? null : before.rows);
        final ChunkedList<Row> taken = asTaken == null ? null
            : list(asTaken, rowIds, before == null ? null : before.asTakenRows);
        return new TableSnapshot(epochMillis, sequence, held, rowIds, layout, taken);
    }

    @SuppressWarnings("unchecked")
    private ChunkedList<Row> list(final int[] named, final ChunkedIds rowIds, final List<Row> before) {
        final Object[][] held = new Object[named.length][];
        for (int i = 0; i < named.length; i++) {
            if (rows[named[i]] == null) {
                final long[] places = WrittenChunk.placesOf(runs[named[i]]);
                final Object[] read = new Object[places.length];
                for (int r = 0; r < read.length; r++) {
                    read[r] = source.row(places[r]);
                }
                rows[named[i]] = read;
            }
            held[i] = rows[named[i]];
            if (!chunks.containsKey(held[i])) {
                chunks.put(held[i], WrittenChunk.ofRuns(runs[named[i]]));
                idsOf.put(held[i], new ChunkOfIds(rowIds, i));
            }
        }
        return ChunkedList.ofChunks(held, (ChunkedList<Row>) before);
    }

    private ChunkedIds idsOf(final int[] named, final ChunkedIds before) {
        final long[][] held = new long[named.length][];
        for (int i = 0; i < named.length; i++) {
            if (ids[named[i]] == null) {
                final long[] places = WrittenChunk.placesOf(runs[named[i]]);
                final long[] read = new long[places.length];
                for (int r = 0; r < read.length; r++) {
                    read[r] = source.id(places[r]);
                }
                ids[named[i]] = read;
            }
            held[i] = ids[named[i]];
        }
        return ChunkedIds.ofChunks(held, before);
    }

    /** What the table's rows are known by from now on: none is written again by the next checkpoint. */
    public WrittenRows written() {
        return new WrittenRows(source.checkpoint(), chunks, idsOf, current, lists);
    }
}
