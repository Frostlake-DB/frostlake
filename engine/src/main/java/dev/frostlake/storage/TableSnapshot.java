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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Immutable timestamped snapshot of the table for time travel. */
public class TableSnapshot {
    public final long epochMillis;
    /** The snapshot's place in the order every table's snapshots were taken in; see {@link SnapshotSequence}. */
    public final long sequence;
    public final List<Row> rows;
    /**
     * Each row's identity, index-aligned with {@link #rows}: a row an UPDATE rewrote keeps its identity, so two
     * snapshots tell an updated row from one deleted and inserted again.
     */
    public final List<Long> rowIds;
    /**
     * The table's shape when the snapshot was taken, or null when the table keeps no structure history. {@link #rows}
     * follow the table's CURRENT columns, which a column DDL rewrites them to; {@link #asTakenRows} keep this shape.
     */
    public final TableStructure layout;
    /**
     * The rows as the snapshot took them, laid out in {@link #layout}: a column dropped since still has its values
     * here. The same list as {@link #rows} until a column DDL rewrites those.
     */
    public final List<Row> asTakenRows;

    public TableSnapshot(final long epochMillis, final long sequence, final List<Row> rows, final List<Long> rowIds) {
        this(epochMillis, sequence, rows, rowIds, null, null);
    }

    /**
     * @param layout      the table's shape when the snapshot was taken, or null
     * @param asTakenRows the rows in that shape, or null when {@code rows} are
     */
    public TableSnapshot(final long epochMillis, final long sequence, final List<Row> rows, final List<Long> rowIds,
                         final TableStructure layout, final List<Row> asTakenRows) {
        this.epochMillis = epochMillis;
        this.sequence = sequence;
        // A list that never changes is kept as it is, shared chunks and all; any other is copied.
        this.rows = rows instanceof ChunkedList ? rows : Collections.unmodifiableList(new ArrayList<>(rows));
        this.rowIds = rowIds instanceof ChunkedIds ? rowIds : ChunkedIds.copyOf(rowIds);
        this.layout = layout;
        this.asTakenRows = asTakenRows != null ? asTakenRows : this.rows;
    }

    /**
     * A snapshot read back from a disk, sharing with the one taken before it the chunks both hold, as the two did in
     * the engine that took them.
     *
     * @param epochMillis when it was taken
     * @param sequence    its place in the order snapshots are taken in
     * @param rows        the rows
     * @param rowIds      their identities
     * @param layout      the table's shape when it was taken, or null
     * @param asTakenRows the rows in that shape, or null when {@code rows} are
     * @param before      the snapshot before it, or null for the first
     * @return the snapshot
     */
    @SuppressWarnings("unchecked")
    public static TableSnapshot restored(final long epochMillis, final long sequence, final List<Row> rows,
                                         final List<Long> rowIds, final TableStructure layout,
                                         final List<Row> asTakenRows, final TableSnapshot before) {
        return new TableSnapshot(epochMillis, sequence,
            ChunkedList.sharing(rows, before == null ? null : (ChunkedList<Row>) before.rows),
            ChunkedIds.sharing(rowIds, before == null ? null : (ChunkedIds) before.rowIds), layout, asTakenRows);
    }

    /**
     * How many rows from a position on this snapshot holds in the very chunk another one holds them in, their
     * identities too.
     *
     * @param from  the position
     * @param other another snapshot of the table
     * @return the count, a whole chunk's, or 0 where the position begins no chunk both hold
     */
    public int sharedFrom(final int from, final TableSnapshot other) {
        if (from % ChunkedList.CHUNK != 0 || !(rows instanceof ChunkedList) || !(other.rows instanceof ChunkedList)
                || !(rowIds instanceof ChunkedIds) || !(other.rowIds instanceof ChunkedIds)) {
            return 0;
        }
        final int chunk = from / ChunkedList.CHUNK;
        @SuppressWarnings("unchecked")
        final boolean shared = ((ChunkedList<Row>) rows).sharesChunk(chunk, (ChunkedList<Row>) other.rows)
            && ((ChunkedIds) rowIds).sharesChunk(chunk, (ChunkedIds) other.rowIds);
        return shared ? ChunkedList.CHUNK : 0;
    }

    /** How many references to rows the snapshot keeps for itself, those of chunks it shares left out. */
    int ownRows() {
        return rows instanceof ChunkedList ? ((ChunkedList<?>) rows).copied() : rows.size();
    }
}
