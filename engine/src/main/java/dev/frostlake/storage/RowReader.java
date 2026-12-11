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

/** What a thread that holds the engine's data still tells of each table whose rows it reads (see {@link RowReads}). */
public interface RowReader {

    /**
     * The calling thread is about to read a table's rows.
     *
     * @param table what holds the rows: a table's storage, or a stream
     */
    void readingRows(RowsLocked table);
}
