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
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.storage.TableRowsState;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A logged refresh of a dynamic table a replay is about to put back, with its inputs as the replay found them at the
 * place in the log at which the refresh read them (see {@link DynamicTableRefreshReplay}).
 */
public final class ReplayedRefresh {

    final LoggedRefresh refresh;
    /** Whether the replay looked at the inputs, and they were what the refresh read. */
    boolean same;
    /** Each input's micro-partitions, by the name the dynamic table keeps them under. */
    final Map<String, Map<Long, Long>> partitions = new LinkedHashMap<String, Map<Long, Long>>();
    /** When each stored table read was made. */
    final Map<String, Instant> created = new LinkedHashMap<String, Instant>();
    /** The dynamic tables read, each with its schema. */
    final Map<DynamicTable, Schema> behind = new LinkedHashMap<DynamicTable, Schema>();
    /** The rows of the relation the table follows the change of. */
    TableRowsState tableRead;
    DynamicTableRefresh upstreamRead;

    ReplayedRefresh(final LoggedRefresh refresh) {
        this.refresh = refresh;
    }

    /** The table, for a message. */
    public String describe() {
        return refresh.database + "." + refresh.schema + "." + refresh.table;
    }
}
