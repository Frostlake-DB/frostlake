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

/**
 * Rows a scan read that know the statistics of the chunks they were stored in: what a filter on a clustering key
 * asks before it reads a chunk's rows (see {@link ChunkBounds}). A chunk is the rows at
 * {@link ScannedRows#CHUNK_ROWS} consecutive positions of the list, the last one maybe fewer.
 */
public interface ChunkDescribed {

    /**
     * How many chunks the rows lie in.
     *
     * @return the count
     */
    int chunks();

    /**
     * Whether the rows still are the rows that were scanned and statistics are kept of a column.
     *
     * @param column the column's position in a row
     * @return whether {@link #bounds} may answer for the column
     */
    boolean describes(int column);

    /**
     * The statistics of a column over the chunk of rows at the positions from {@code chunk * CHUNK_ROWS} on.
     *
     * @param chunk  the chunk's number
     * @param column the column's position in a row
     * @return the statistics, or null where none describe those rows
     */
    ChunkBounds bounds(int chunk, int column);

    /**
     * The least and the greatest value of a column over all the rows, where they were read for a statement before and
     * the rows still are the ones that were scanned (see {@link ChunkBoundsSource#columnBounds}).
     *
     * @param column the column's position in a row, one of a clustering key or not
     * @return the two values, none where a row holds a NULL or there is no row; null where they are not known
     */
    default List<Object> keptBounds(final int column) {
        return null;
    }

    /**
     * Keeps what {@link #keptBounds} answers from now on, where the rows still are the ones that were scanned.
     *
     * @param column           the column's position in a row
     * @param leastAndGreatest the two values, none where a row holds a NULL or there is no row
     */
    default void keepBounds(final int column, final List<Object> leastAndGreatest) {
        // Rows that are kept nowhere are read again.
    }
}
