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

import java.util.List;
import java.util.Map;

/**
 * Which rows of a table the last checkpoint wrote and where they lie: its chunks by the object each is, with the
 * identities of its rows, and the rows the table held then. A chunk that is still the same object holds the same rows,
 * since neither a chunk nor a stored row changes; of any other the rows are looked up one by one (see
 * {@link RowPlacer}).
 */
public final class WrittenRows {

    /** The number of the checkpoint the places are of. */
    private final long checkpoint;
    private final Map<Object[], WrittenChunk> chunks;
    private final Map<Object[], ChunkOfIds> ids;
    private final PlacedList current;
    /** The lists kept in no chunks of their own, a point's of the history whose rows a column change wrote anew. */
    private final Map<List<Row>, ChunkedList<Row>> lists;

    WrittenRows(final long checkpoint, final Map<Object[], WrittenChunk> chunks, final Map<Object[], ChunkOfIds> ids,
                final PlacedList current, final Map<List<Row>, ChunkedList<Row>> lists) {
        this.checkpoint = checkpoint;
        this.chunks = chunks;
        this.ids = ids;
        this.current = current;
        this.lists = lists;
    }

    /** The number of the checkpoint the places are of. */
    public long checkpoint() {
        return checkpoint;
    }

    /** How many runs of places the table's own rows take for each chunk of them, on average. */
    public int runsOfAChunk() {
        return current.runsOfAChunk();
    }

    /** The table's rows as the checkpoint found them. */
    PlacedList current() {
        return current;
    }

    /** The chunks a list with none of its own was given, or null for one the checkpoint did not hold. */
    ChunkedList<Row> chunkedAs(final List<Row> list) {
        return lists.get(list);
    }

    /** Where a list's chunk lies, or null where the checkpoint did not write that chunk under these identities. */
    WrittenChunk placeOf(final ChunkedList<Row> rows, final ChunkedIds rowIds, final int chunk) {
        final WrittenChunk known = chunks.get(rows.chunk(chunk));
        return known != null && ids.get(rows.chunk(chunk)).sameAs(rowIds, chunk) ? known : null;
    }

    /** Every chunk, by the object it is, with where its rows lie. */
    public Map<Object[], WrittenChunk> chunks() {
        return chunks;
    }

    /**
     * The identity of a chunk's row.
     *
     * @param chunk the chunk
     * @param row   the row's position in it
     * @return the identity it was written under
     */
    public long idOf(final Object[] chunk, final int row) {
        return ids.get(chunk).get(row);
    }
}
