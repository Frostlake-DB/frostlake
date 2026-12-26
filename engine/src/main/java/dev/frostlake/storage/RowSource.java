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

/** The rows of a checkpoint read back, by their places (see {@link WrittenChunk}). */
public interface RowSource {

    /**
     * The row at a place.
     *
     * @param place the place
     * @return the row
     */
    Row row(long place);

    /**
     * Its identity.
     *
     * @param place the place
     * @return the identity
     */
    long id(long place);

    /**
     * Notes the object a table stored for the row, which whatever else holds the row is given from then on.
     *
     * @param place  the place
     * @param stored the stored row
     */
    void keep(long place, Row stored);

    /** The number of the checkpoint the places are of. */
    long checkpoint();
}
