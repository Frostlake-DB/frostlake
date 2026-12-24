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
}
