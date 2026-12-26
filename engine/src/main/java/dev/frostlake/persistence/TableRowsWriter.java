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

package dev.frostlake.persistence;

import dev.frostlake.metastore.model.Table;
import dev.frostlake.storage.TableStorage;

import java.io.IOException;

/** Writes a table's rows apart from what a snapshot of the engine's state says of the table. */
interface TableRowsWriter {

    /**
     * Writes the rows a table holds and those of its time-travel history.
     *
     * @param table   the table
     * @param storage its storage
     * @param into    takes where they lie, and the history without its rows
     * @throws IOException when they cannot be written
     */
    void write(Table table, TableStorage storage, TableDataSnapshot into) throws IOException;
}
