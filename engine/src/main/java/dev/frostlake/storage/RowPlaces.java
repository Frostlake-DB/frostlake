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

/**
 * Where the rows of a checkpoint lie on the disk. A row's place is a number: the frame that holds it and its position
 * there (see {@link WrittenChunk}).
 */
public interface RowPlaces {

    /**
     * Writes a row that has no place yet.
     *
     * @param row the row
     * @param id  its identity
     * @return its place
     * @throws IOException when it cannot be written
     */
    long write(Row row, long id) throws IOException;

    /**
     * Whether rows written before stay where they are: false for those of a file that is to go.
     *
     * @param place the place of any row of a frame
     * @return whether the rows of that frame keep their places
     */
    boolean stays(long place);
}
