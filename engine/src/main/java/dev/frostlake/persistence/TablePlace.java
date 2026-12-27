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

/** Where a table of a secondary database stands: what a refresh's file names a table by whose rows it leaves out. */
public final class TablePlace {

    private final String schema;
    private final String table;

    /**
     * @param schema the table's schema, as stored
     * @param table  the table's name, as stored
     */
    public TablePlace(final String schema, final String table) {
        this.schema = schema;
        this.table = table;
    }

    /** The table's schema, as stored. */
    public String schema() {
        return schema;
    }

    /** The table's name, as stored. */
    public String table() {
        return table;
    }
}
