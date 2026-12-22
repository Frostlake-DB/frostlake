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

package dev.frostlake.metastore;

import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;

/** One file a COPY loaded, beside the table it loaded and that table's schema, both under the names they have now. */
public final class ListedLoad {

    private final Schema schema;
    private final Table table;
    private final LoadRecord load;

    ListedLoad(final Schema schema, final Table table, final LoadRecord load) {
        this.schema = schema;
        this.table = table;
        this.load = load;
    }

    public Schema getSchema() {
        return schema;
    }

    public Table getTable() {
        return table;
    }

    public LoadRecord getLoad() {
        return load;
    }
}
