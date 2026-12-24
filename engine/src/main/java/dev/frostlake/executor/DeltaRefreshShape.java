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
package dev.frostlake.executor;

import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.Table;

/**
 * How a dynamic table's query is refreshed by the change of its one input, as {@link DynamicTableDeltaRule} judged
 * it: the input it reads, the query that answers the table's rows for a set of the input's rows, each with the row
 * it came from, and - for a query that keeps one row of each key - the columns that are the key.
 */
final class DeltaRefreshShape {

    /** The table the query reads, or null where it reads a dynamic table. */
    final Table table;
    /** The dynamic table the query reads, or null where it reads a table. */
    final DynamicTable upstream;
    /** The input's name as the query writes it, in upper case. */
    final String written;
    /** The input's bare name, in upper case. */
    final String bare;
    /** The query over the input's rows, the place of the row each answer came from after its own items. */
    final String lineageQuery;
    /**
     * The query that answers only the place of the row each of the table's rows came from, or null where every
     * input row answers one row of the table.
     */
    final String placesQuery;
    /** Where the key's columns stand in the input's rows, for a query that keeps one row of each key; else null. */
    final int[] keyColumns;
    /** Whether the table's rows are known by the identity of the input row each came from. */
    final boolean identified;

    DeltaRefreshShape(final Table table, final DynamicTable upstream, final String written, final String bare,
                      final String lineageQuery, final String placesQuery, final int[] keyColumns,
                      final boolean identified) {
        this.table = table;
        this.upstream = upstream;
        this.written = written;
        this.bare = bare;
        this.lineageQuery = lineageQuery;
        this.placesQuery = placesQuery;
        this.keyColumns = keyColumns;
        this.identified = identified;
    }
}
