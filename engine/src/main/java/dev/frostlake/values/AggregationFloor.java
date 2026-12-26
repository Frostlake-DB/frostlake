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
package dev.frostlake.values;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What an aggregation policy asks of a query that reads a relation's rows: the smallest group whose values it may
 * show, and the columns whose distinct values count as one entity. A derived table, a common table expression or a
 * view that hands the rows out unaggregated carries it on to the query reading it.
 */
public final class AggregationFloor {

    private final int minGroupSize;

    private final List<String> entityKey;

    private final FloorRows counted;

    /**
     * @param minGroupSize the smallest group shown; 0 shows every group, one without a row included
     * @param entityKey    the relation's columns naming an entity; empty where every row is one
     */
    public AggregationFloor(final int minGroupSize, final List<String> entityKey) {
        this(minGroupSize, entityKey, null);
    }

    private AggregationFloor(final int minGroupSize, final List<String> entityKey, final FloorRows counted) {
        this.minGroupSize = minGroupSize;
        this.entityKey = new ArrayList<>(entityKey);
        this.counted = counted;
    }

    /** The smallest group whose values a query may show. */
    public int getMinGroupSize() {
        return minGroupSize;
    }

    /** The relation's columns naming an entity; empty where every row is one. */
    public List<String> getEntityKey() {
        return new ArrayList<>(entityKey);
    }

    /** The rows of the relation the floor counts, those one arm gives a UNION ALL; null where it counts every row. */
    public FloorRows getCounted() {
        return counted;
    }

    /**
     * The floor over a relation of several arms' rows, one of which it guards.
     *
     * @param rows that arm's rows, or null to count every row
     * @return the floor
     */
    public AggregationFloor counting(final FloorRows rows) {
        return new AggregationFloor(minGroupSize, entityKey, rows);
    }

    /**
     * The floor over a relation whose columns take other names or places. An entity key one of whose columns the
     * relation no longer holds counts rows from there on.
     *
     * @param from the columns' names before
     * @param to   their names after, index-aligned; null for a column not handed on
     * @return the floor
     */
    public AggregationFloor renamed(final List<String> from, final List<String> to) {
        final List<String> key = new ArrayList<>();
        for (final String column : entityKey) {
            String name = null;
            for (int i = 0; i < from.size() && i < to.size() && name == null; i++) {
                if (from.get(i) != null && from.get(i).toUpperCase(Locale.ROOT)
                        .equals(column.toUpperCase(Locale.ROOT))) {
                    name = to.get(i);
                }
            }
            if (name == null) {
                return withoutEntityKey();
            }
            key.add(name);
        }
        return new AggregationFloor(minGroupSize, key, counted);
    }

    /** The floor counting rows. */
    public AggregationFloor withoutEntityKey() {
        return entityKey.isEmpty() ? this : new AggregationFloor(minGroupSize, new ArrayList<String>(), counted);
    }
}
