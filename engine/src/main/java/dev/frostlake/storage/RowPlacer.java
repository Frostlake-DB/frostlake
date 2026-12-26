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

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds the place on the disk of every row a checkpoint names of one table - of the rows it holds and of those its
 * time-travel history does - and has the rows written that have none. A chunk the last checkpoint wrote, or one shared
 * by two points of the history, is known by the object it is; of any other chunk each row is looked for in the list
 * before it, in the rows the last checkpoint found, and in those of the table this one was cloned from.
 *
 * <p>The lists are placed oldest first and the table's own rows last, so that a row is written with the first list that
 * holds it and found by the others.
 */
public final class RowPlacer {

    private static final long NONE = -1L;

    private final long checkpoint;
    private final WrittenRows before;
    private final RowPlaces places;
    /** Where rows went that lay in a file that is to go, shared by every table that holds them. */
    private final MovedPlaces moved;
    /** Where this table's rows went, where all of them are written again; null where they are not. */
    private final MovedPlaces afresh;
    private final Map<Object[], WrittenChunk> chunks = new IdentityHashMap<Object[], WrittenChunk>();
    private final Map<Object[], ChunkOfIds> ids = new IdentityHashMap<Object[], ChunkOfIds>();
    private final Map<List<Row>, ChunkedList<Row>> lists = new IdentityHashMap<List<Row>, ChunkedList<Row>>();
    private final List<PlacedList> known = new ArrayList<PlacedList>();
    /** The list placed last, and beside it the last one of rows as a point took them in a shape since left. */
    private PlacedList last;
    private PlacedList lastTaken;

    /**
     * @param checkpoint the number of the checkpoint being written
     * @param before     what the last successful one wrote of the table, or null
     * @param origin     what is known of the table it was cloned from, or null
     * @param places     writes the rows
     * @param moved      where the rows of files that are to go went
     * @param afresh     whether every row is written again, one after the other
     */
    public RowPlacer(final long checkpoint, final WrittenRows before, final WrittenRows origin,
                     final RowPlaces places, final MovedPlaces moved, final boolean afresh) {
        this.checkpoint = checkpoint;
        this.before = before;
        this.places = places;
        this.moved = moved;
        this.afresh = afresh ? new MovedPlaces() : null;
        if (before != null) {
            known.add(before.current());
        }
        if (origin != null) {
            known.add(origin.current());
        }
    }

    /**
     * Places a list of rows.
     *
     * @param given    the rows
     * @param givenIds their identities
     * @param asTaken  whether these are a point's rows as it took them, in a shape the table has left since
     * @return where its chunks lie
     * @throws IOException when a row cannot be written
     */
    public WrittenChunk[] place(final List<Row> given, final List<Long> givenIds, final boolean asTaken)
            throws IOException {
        final ChunkedList<Row> rows = chunked(given, asTaken ? lastTaken : last);
        final ChunkedIds rowIds = PlacedList.identities(givenIds);
        final WrittenChunk[] placed = new WrittenChunk[rows.chunkCount()];
        rewind(last);
        rewind(lastTaken);
        for (final PlacedList list : known) {
            list.rewind();
        }
        for (int chunk = 0; chunk < placed.length; chunk++) {
            final Object[] held = rows.chunk(chunk);
            placed[chunk] = chunks.get(held);
            if (placed[chunk] != null && ids.get(held).sameAs(rowIds, chunk)) {
                continue;
            }
            final WrittenChunk stood = before == null ? null : before.placeOf(rows, rowIds, chunk);
            if (stood == null) {
                placed[chunk] = placeRows(held, rowIds, chunk * ChunkedList.CHUNK);
            } else {
                placed[chunk] = stays(stood) ? stood : settled(stood, held, rowIds, chunk * ChunkedList.CHUNK);
            }
            chunks.put(held, placed[chunk]);
            ids.put(held, new ChunkOfIds(rowIds, chunk));
        }
        final PlacedList list = new PlacedList(rows, rowIds, placed);
        if (asTaken) {
            lastTaken = list;
        } else {
            last = list;
        }
        return placed;
    }

    /**
     * What was written, the last list placed being the table's own rows.
     *
     * @return what the next checkpoint begins with, once this one is successful
     */
    public WrittenRows written() {
        for (final PlacedList list : known) {
            list.rest();
        }
        last.rest();
        return new WrittenRows(checkpoint, chunks, ids, last, lists);
    }

    /** A list in chunks: its own, those it was given for the last checkpoint, or new ones shared where they can be. */
    private ChunkedList<Row> chunked(final List<Row> given, final PlacedList beside) {
        if (given instanceof ChunkedList) {
            return (ChunkedList<Row>) given;
        }
        ChunkedList<Row> rows = lists.get(given);
        if (rows == null) {
            rows = before == null ? null : before.chunkedAs(given);
        }
        if (rows == null) {
            rows = ChunkedList.sharing(given, beside == null ? null : beside.rows());
        }
        lists.put(given, rows);
        return rows;
    }

    private static void rewind(final PlacedList list) {
        if (list != null) {
            list.rewind();
        }
    }

    private boolean stays(final WrittenChunk chunk) {
        final long[] runs = chunk.runs();
        for (int r = 0; r < runs.length; r += 2) {
            if (afresh != null || !places.stays(runs[r])) {
                return false;
            }
        }
        return true;
    }

    private WrittenChunk placeRows(final Object[] rows, final ChunkedIds rowIds, final int from) throws IOException {
        final long[] found = new long[rows.length];
        for (int i = 0; i < rows.length; i++) {
            final Row row = (Row) rows[i];
            final long id = rowIds.getLong(from + i);
            // What this checkpoint has placed is where it is to be.
            long place = last == null ? NONE : last.placeOf(row, id);
            if (place < 0 && lastTaken != null) {
                place = lastTaken.placeOf(row, id);
            }
            for (int k = 0; place < 0 && k < known.size(); k++) {
                place = known.get(k).placeOf(row, id);
                if (place >= 0) {
                    place = settled(place, row, id);
                }
            }
            found[i] = place >= 0 ? place : places.write(row, id);
        }
        return WrittenChunk.of(found, rows.length);
    }

    private WrittenChunk settled(final WrittenChunk chunk, final Object[] rows, final ChunkedIds rowIds,
                                 final int from) throws IOException {
        final long[] found = chunk.places();
        for (int i = 0; i < found.length; i++) {
            found[i] = settled(found[i], (Row) rows[i], rowIds.getLong(from + i));
        }
        return WrittenChunk.of(found, found.length);
    }

    /** A row's place from now on: the one it has, or another where its file is to go or its table is written again. */
    private long settled(final long place, final Row row, final long id) throws IOException {
        final MovedPlaces map = afresh != null ? afresh : places.stays(place) ? null : moved;
        if (map == null) {
            return place;
        }
        long now = map.of(place);
        if (now < 0) {
            now = places.write(row, id);
            map.put(place, now);
        }
        return now;
    }
}
