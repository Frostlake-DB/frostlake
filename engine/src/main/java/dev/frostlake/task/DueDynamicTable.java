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

package dev.frostlake.task;

import dev.frostlake.metastore.model.DynamicTable;

/**
 * A dynamic table a look of the scheduler found due a refresh: where it lives, the role that owns it, and the very
 * table, which tells it apart from one a statement has since put under its name.
 */
final class DueDynamicTable {

    private final String database;
    private final String schema;
    private final String owner;
    private final DynamicTable table;

    /**
     * @param database the table's database
     * @param schema   the table's schema
     * @param owner    the role that owns the table
     * @param table    the table
     */
    DueDynamicTable(final String database, final String schema, final String owner, final DynamicTable table) {
        this.database = database;
        this.schema = schema;
        this.owner = owner;
        this.table = table;
    }

    String getDatabase() {
        return database;
    }

    String getSchema() {
        return schema;
    }

    String getName() {
        return table.getName();
    }

    String getOwner() {
        return owner;
    }

    DynamicTable getTable() {
        return table;
    }
}
