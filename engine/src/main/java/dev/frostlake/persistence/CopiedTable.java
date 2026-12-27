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

import dev.frostlake.storage.Row;

import java.util.List;

/**
 * The rows one table of a {@link DatabaseCopy} held at the copy's moment, with each row's identity: lists that never
 * change. A copy handed over inside one process holds the source table's own row objects, which no write changes in
 * place; one read from a stream holds rows of its own.
 */
public final class CopiedTable {

    private final String schema;
    private final String table;
    private final List<Row> rows;
    private final List<Long> ids;
    private final long writeMark;
    private final boolean shared;

    /**
     * @param schema    the table's schema, as stored
     * @param table     the table's name, as stored
     * @param rows      the rows, never changed from here on
     * @param ids       their identities, index-aligned
     * @param writeMark the source storage's write mark at the copy's moment
     * @param shared    whether the rows are row objects a table holds already
     */
    public CopiedTable(final String schema, final String table, final List<Row> rows, final List<Long> ids,
                       final long writeMark, final boolean shared) {
        this.schema = schema;
        this.table = table;
        this.rows = rows;
        this.ids = ids;
        this.writeMark = writeMark;
        this.shared = shared;
    }

    /** The table's schema, as stored. */
    public String schema() {
        return schema;
    }

    /** The table's name, as stored. */
    public String table() {
        return table;
    }

    /** The rows, in the table's order. */
    public List<Row> rows() {
        return rows;
    }

    /** The rows' identities, index-aligned with {@link #rows}. */
    public List<Long> ids() {
        return ids;
    }

    /** The source storage's write mark at the copy's moment: the same while no statement wrote the table. */
    public long writeMark() {
        return writeMark;
    }

    /** Whether the rows are row objects a table holds already, the source or the one refreshed, not new ones. */
    public boolean isShared() {
        return shared;
    }
}
