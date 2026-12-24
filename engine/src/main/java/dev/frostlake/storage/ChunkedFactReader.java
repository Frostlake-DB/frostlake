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
 * A fact of a table's rows that the chunks the rows are kept in can each tell their part of: the fact of the whole
 * table is put together from the parts, in the chunks' order, and a chunk no write touched tells the part it told
 * before (see {@link TableStorage#columnFact}). A statement that plans over a table written since the last one
 * then reads the chunks written, not every row.
 *
 * <p>What the parts put together answer is what {@link #read} answers over all the rows: the same fact, to the
 * value that stands for it.
 *
 * @param <P> a chunk's part of the fact, never null
 * @param <T> the fact
 */
public interface ChunkedFactReader<P, T> extends ColumnFactReader<T> {

    /**
     * Reads a chunk's part of the fact.
     *
     * @param chunk the rows of one chunk, or of any stretch of the table
     * @return the part
     */
    P part(List<Row> chunk);

    /**
     * Puts the fact together.
     *
     * @param parts the parts of the table's chunks, in the chunks' order
     * @return the fact, which may be null
     */
    T whole(List<P> parts);
}
