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

import dev.frostlake.storage.ReadMark;

/**
 * Where a dynamic table's publications stood when a statement first read the table without holding the engine's
 * data. What the statement read stands while no refresh has begun to put its rows in place since, and none was
 * putting them in place then: a refresh changes the rows, the row identities, the data timestamp and the history in
 * several steps, which a statement must read as one.
 */
final class DynamicTablePublicationMark implements ReadMark {

    private final DynamicTable table;
    private final long count;

    /**
     * @param table the table read
     * @param count its count of publications, read before anything else of the table
     */
    DynamicTablePublicationMark(final DynamicTable table, final long count) {
        this.table = table;
        this.count = count;
    }

    @Override
    public boolean stands() {
        return (count & 1L) == 0L && table.publicationCount() == count;
    }
}
