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
import dev.frostlake.metastore.model.Schema;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The micro-partitions of everything a dynamic table's query reads, as they stood when a refresh looked: what the
 * refresh's history row counts as changed data and what the next refresh compares, for a refresh that is published
 * later than it looked. Rows written to an input between the look and the publication are not of this refresh: read
 * as it publishes, they would count as read, and the next refresh would find nothing new in them.
 */
final class DynamicTableInputsRead {

    private final Map<String, Map<Long, Long>> partitions = new HashMap<>();
    private final Map<String, Instant> refreshed = new HashMap<>();

    private Map<DynamicTable, Schema> behind;
    private String definitions;

    /** Keeps the dynamic tables the query reads and what it reads beside its inputs' rows, as the look found them. */
    void keepBehind(final Map<DynamicTable, Schema> tables, final String read) {
        behind = new LinkedHashMap<DynamicTable, Schema>(tables);
        definitions = read;
    }

    /** The dynamic tables the query reads as the look found them, or null where the look kept none. */
    Map<DynamicTable, Schema> behind() {
        return behind;
    }

    /** What the query reads beside its inputs' rows as the look found it; null where it is not repeatable. */
    String definitions() {
        return definitions;
    }

    /** Keeps an input's micro-partitions, by its kind and name. */
    void keep(final String kind, final String name, final Map<Long, Long> held) {
        partitions.put(kind + ' ' + name, new LinkedHashMap<Long, Long>(held));
    }

    /** Keeps when a dynamic table the query reads had last refreshed. */
    void keepRefreshed(final String name, final Instant time) {
        refreshed.put(name, time);
    }

    /** An input's micro-partitions as the look found them, or null where the look kept none for it. */
    Map<Long, Long> of(final String kind, final String name) {
        return partitions.get(kind + ' ' + name);
    }

    /** Whether the look kept when a dynamic table had last refreshed. */
    boolean keepsRefreshed(final String name) {
        return refreshed.containsKey(name);
    }

    /** When a dynamic table the query reads had last refreshed, as the look found it. */
    Instant refreshedAt(final String name) {
        return refreshed.get(name);
    }
}
