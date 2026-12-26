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

import dev.frostlake.storage.ChunkBoundsSource;

import java.util.Collections;
import java.util.List;

/**
 * The rows one refresh of a dynamic table left, laid out grouped by the first column of the table's clustering key
 * that is named as it is: the same rows, in another order, with the statistics of their chunks (see
 * {@link RowGrouping}, {@link RefreshRowBounds}). A read filtered on that column takes these in place of the
 * refresh's own list, so that the rows of one value stand in few chunks and the filter skips the others.
 *
 * <p>It is the table's rows and nothing else: no value is mapped to a row or to a position, and a reader finds a
 * value's rows only by reading every chunk whose least and greatest value let it be there. The rows of one key
 * value stand in the order the refresh left them in, so a read of one value answers them in that order whichever
 * list it took. Rows a key does not group - it holds too many values - stand as the refresh left them, and where
 * that is so for the whole list this holds the refresh's own.
 */
public final class GroupedRows {

    private final long rowsVersion;
    private final int column;
    private final List<List<Object>> rows;
    private final ChunkBoundsSource bounds;

    GroupedRows(final long rowsVersion, final int column, final List<List<Object>> rows,
                final ChunkBoundsSource bounds) {
        this.rowsVersion = rowsVersion;
        this.column = column;
        this.rows = rows;
        this.bounds = bounds;
    }

    /**
     * Whether these are the rows of a refresh, grouped by the given column.
     *
     * @param refresh a refresh of the table
     * @param key     the position of the column
     * @return whether a reader of that refresh's rows may read these in their place
     */
    public boolean isOf(final DynamicTableRefresh refresh, final int key) {
        return rowsVersion == refresh.rowsVersion() && column == key;
    }

    /** How many rows there are: as many as the refresh left. */
    public int size() {
        return rows.size();
    }

    /**
     * One row as the refresh keeps it: the list itself, which a reader copies before it changes anything.
     *
     * @param index the row's place in the grouped order
     * @return the row's values
     */
    public List<Object> rowAt(final int index) {
        return rows.get(index);
    }

    /** The rows in the grouped order, each as the refresh keeps it: a list nothing changes. */
    public List<List<Object>> rows() {
        return Collections.unmodifiableList(rows);
    }

    /** What knows the statistics of the rows' chunks, in the grouped order. */
    public ChunkBoundsSource bounds() {
        return bounds;
    }
}
