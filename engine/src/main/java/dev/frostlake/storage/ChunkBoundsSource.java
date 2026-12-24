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
 * Rows that never change, kept in chunks of {@link ScannedRows#CHUNK_ROWS} by position, which know each chunk's
 * statistics of a column: a table's rows as a snapshot took them, a dynamic table's as a refresh left them.
 */
public interface ChunkBoundsSource {

    /**
     * The statistics of one column over one chunk, drawn the first time they are asked for and kept with the chunk.
     *
     * @param chunk  the chunk's number, the position of its first row divided by the rows of a chunk
     * @param column the column's position in a row
     * @return the statistics
     */
    ChunkBounds boundsOf(int chunk, int column);
}
