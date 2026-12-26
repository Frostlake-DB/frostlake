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

import dev.frostlake.executor.operators.RowsProvider;
import dev.frostlake.storage.Row;
import dev.frostlake.values.AggregationFloor;
import dev.frostlake.values.FloorRows;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How many entities of one relation under an aggregation policy a group of a query's rows holds. Without an entity
 * key every row of the relation is one. A join repeats a row, and a repeated row is still one: a row of the relation
 * is known there by its values, and as many rows alike count as the relation itself holds. Of a UNION ALL's rows a
 * policy counts those its own arm gives (see {@link FloorRows}). Under an entity key the rows a select hands out stand
 * for their entities, so a query around a select that drops the key's columns still counts entities.
 */
final class FloorCount {

    private final AggregationFloor floor;
    /** Where the relation's columns begin in the query's rows, and how many they are. */
    private final int offset;
    private final int width;
    /** The entity key's places in the query's rows; empty where rows are counted. */
    private final List<Integer> keyPlaces;
    private final boolean repeated;
    /** The relation's own rows, or null where they are not known. */
    private final RowsProvider source;
    /** The guarded rows the select's output rows stand for; null where each stands for one of its own. */
    private final FloorRows handedOn;
    private FloorRows held;

    /**
     * @param floor     the policy's floor
     * @param offset    where the relation's columns begin in the query's rows
     * @param width     how many they are
     * @param keyPlaces the entity key's places in the query's rows; empty to count rows
     * @param repeated  whether the query may repeat a row of the relation
     * @param source    the relation's own rows, or null where they are not known
     */
    FloorCount(final AggregationFloor floor, final int offset, final int width, final List<Integer> keyPlaces,
               final boolean repeated, final RowsProvider source) {
        this.floor = floor;
        this.offset = offset;
        this.width = width;
        this.keyPlaces = keyPlaces;
        this.repeated = repeated;
        this.source = source;
        this.handedOn = floor.getCounted() == null && (!repeated || source == null) && keyPlaces.isEmpty() ? null
            : new FloorRows();
    }

    AggregationFloor floor() {
        return floor;
    }

    int offset() {
        return offset;
    }

    int width() {
        return width;
    }

    /** The floor over the select's output rows, where the select hands its relations' rows out. */
    AggregationFloor handedOn() {
        return floor.counting(handedOn);
    }

    /** Whether the select's output rows stand for other rows than their own. */
    boolean tracksRows() {
        return handedOn != null;
    }

    /**
     * Notes which guarded row each of the select's output rows stands for.
     *
     * @param read     the rows the select list read
     * @param answered what it made of each, index-aligned
     */
    void handOn(final List<Row> read, final List<Row> answered) {
        handedOn.begin();
        final Map<List<Object>, Integer> met = new HashMap<>();
        for (int i = 0; i < read.size() && i < answered.size(); i++) {
            final List<Object> values = values(read.get(i));
            final List<Object> shown = answered.get(i).getValues();
            final Object row = rowOf(values, shown, met, i);
            if (row != null) {
                // Under an entity key an output row stands for its entity, which a select dropping the key's
                // columns goes on counting.
                handedOn.add(shown, keyPlaces.isEmpty() ? row : entityOf(read.get(i)));
            }
        }
    }

    private List<Object> entityOf(final Row row) {
        final List<Object> entity = new ArrayList<>(keyPlaces.size());
        for (final Integer place : keyPlaces) {
            entity.add(place.intValue() < row.getValues().size() ? row.getValue(place.intValue()) : null);
        }
        return entity;
    }

    /** Whether a group holds as many entities as the policy asks for. */
    boolean reachedBy(final List<Row> rows) {
        final Set<Object> found = new HashSet<>();
        final Map<List<Object>, Integer> met = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            final Row row = rows.get(i);
            final Object own = rowOf(values(row), Collections.emptyList(), met, i);
            if (own == null) {
                continue;
            }
            if (keyPlaces.isEmpty()) {
                found.add(own);
                continue;
            }
            found.add(entityOf(row));
        }
        return found.size() >= floor.getMinGroupSize();
    }

    /**
     * What tells the guarded row a row stands for from every other, or null where it stands for none: rows alike stand
     * for the guarded rows of their values in turn.
     *
     * @param values the relation's values in the row
     * @param shown  what the select list made of them, among which rows alike are counted
     * @param met    how often each was met before
     * @param place  the row's place, which tells it apart where it is a row of its own
     */
    private Object rowOf(final List<Object> values, final List<Object> shown, final Map<List<Object>, Integer> met,
                         final int place) {
        final FloorRows known = floor.getCounted() != null && floor.getCounted().isKnown() ? floor.getCounted()
            : repeated && source != null ? held() : null;
        if (known == null) {
            return repeated && holdsOnlyNulls(values) ? null : Integer.valueOf(place);
        }
        final List<Object> rows = known.rowsOf(values);
        if (rows.isEmpty()) {
            return null;
        }
        if (rows.size() == 1) {
            return rows.get(0);
        }
        final List<Object> alike = new ArrayList<>(values);
        alike.addAll(shown);
        final int before = met.containsKey(alike) ? met.get(alike).intValue() : 0;
        met.put(alike, Integer.valueOf(before + 1));
        return rows.get(before % rows.size());
    }

    private List<Object> values(final Row row) {
        final List<Object> all = row.getValues();
        final int end = Math.min(offset + width, all.size());
        return offset >= end ? new ArrayList<Object>() : new ArrayList<Object>(all.subList(offset, end));
    }

    /** Whether an outer join may have supplied these values, the relation's own rows not being known. */
    private static boolean holdsOnlyNulls(final List<Object> values) {
        for (final Object value : values) {
            if (value != null) {
                return false;
            }
        }
        return true;
    }

    private FloorRows held() {
        if (held == null) {
            held = new FloorRows();
            held.begin();
            int place = 0;
            for (final Row row : source.rows()) {
                held.add(row.getValues(), Integer.valueOf(place++));
            }
        }
        return held;
    }
}
