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

import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.operators.RowsProvider;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.values.AggregationFloor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The aggregation policies one select is under: those of every relation it reads, attached to the relation or
 * carried by a derived one that hands the rows out unaggregated. A group is shown where it holds enough entities of
 * each of them.
 */
final class GroupFloors {

    /** A select under no aggregation policy. */
    static final GroupFloors NONE = new GroupFloors(Collections.<FloorCount>emptyList());

    private final List<FloorCount> counts;

    /** Whether the groups are matched by their keys with the row around the select, which a folded group's never are. */
    private final boolean matchedByKey;

    private GroupFloors(final List<FloorCount> counts) {
        this(counts, false);
    }

    private GroupFloors(final List<FloorCount> counts, final boolean matchedByKey) {
        this.counts = counts;
        this.matchedByKey = matchedByKey;
    }

    /**
     * The policies of the relations a FROM clause joins.
     *
     * @param executor the executor, which reads a policy's body
     * @param tables   the relations, in the order their columns stand in the joined rows
     * @param sources  each relation's own rows, where they are known
     * @return the policies; {@link #NONE} where no relation is under one
     */
    static GroupFloors over(final QueryExecutor executor, final List<Table> tables,
                            final Map<Table, RowsProvider> sources) {
        List<FloorCount> counts = null;
        int offset = 0;
        for (final Table table : tables) {
            for (final AggregationFloor floor : executor.aggregationFloors(table)) {
                if (counts == null) {
                    counts = new ArrayList<>();
                }
                counts.add(new FloorCount(floor, offset, table.columnCount(), places(floor, table, offset),
                    tables.size() > 1, sources.get(table)));
            }
            offset += table.columnCount();
        }
        return counts == null ? NONE : new GroupFloors(counts);
    }

    private static List<Integer> places(final AggregationFloor floor, final Table table, final int offset) {
        final List<Integer> places = new ArrayList<>();
        for (final String column : floor.getEntityKey()) {
            final int index = table.getColumnIndex(column);
            if (index < 0) {
                return new ArrayList<>();
            }
            places.add(Integer.valueOf(offset + index));
        }
        return places;
    }

    boolean isEmpty() {
        return counts.isEmpty();
    }

    /** The same policies over rows of another shape, which are counted as they are. */
    GroupFloors reshaped() {
        if (isEmpty()) {
            return this;
        }
        final List<FloorCount> reshaped = new ArrayList<>();
        for (final FloorCount count : counts) {
            reshaped.add(new FloorCount(count.floor().withoutEntityKey().counting(null), 0, 0,
                new ArrayList<Integer>(), false, null));
        }
        return new GroupFloors(reshaped);
    }

    /** The same policies over a grouping whose groups a query around it matches with its row by their keys. */
    GroupFloors matchedByKey() {
        return new GroupFloors(counts, true);
    }

    boolean isMatchedByKey() {
        return matchedByKey;
    }

    /** Whether the select's output rows stand for other rows of a guarded relation than their own. */
    boolean tracksRows() {
        for (final FloorCount count : counts) {
            if (count.tracksRows()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Notes which guarded row each output row stands for, for the query reading this select's rows.
     *
     * @param read     the rows the select list read
     * @param answered what it made of each, index-aligned
     */
    void handOn(final List<Row> read, final List<Row> answered) {
        for (final FloorCount count : counts) {
            if (count.tracksRows()) {
                count.handOn(read, answered);
            }
        }
    }

    /** Whether a group holds as many entities as every policy asks for. */
    boolean reachedBy(final List<Row> rows) {
        for (final FloorCount count : counts) {
            if (!count.reachedBy(rows)) {
                return false;
            }
        }
        return true;
    }

    /**
     * What the query reading this select's rows is under, where the select hands them out: an entity key stays one
     * while every column of it is among the select's own.
     *
     * @param items   each output column's expression as written, or null
     * @param columns the output columns
     * @param tables  the relations the select reads
     * @param aliases the names it gives them
     * @return the floors to carry on
     */
    List<AggregationFloor> handedOn(final List<String> items, final List<ResultSetColumn> columns,
                                    final List<Table> tables, final Map<String, Table> aliases) {
        final List<AggregationFloor> floors = new ArrayList<>();
        for (final FloorCount count : counts) {
            if (count.floor().getEntityKey().isEmpty() || count.width() == 0) {
                floors.add(count.handedOn().withoutEntityKey());
                continue;
            }
            Table relation = null;
            int offset = 0;
            for (final Table table : tables) {
                if (offset == count.offset() && table.columnCount() > 0) {
                    relation = table;
                }
                offset += table.columnCount();
            }
            final List<String> from = new ArrayList<>();
            final List<String> to = new ArrayList<>();
            for (int i = 0; i < columns.size() && i < items.size(); i++) {
                from.add(columnRead(items.get(i), relation, tables, aliases));
                to.add(columns.get(i).getName());
            }
            floors.add(count.handedOn().renamed(from, to));
        }
        return floors;
    }

    /** The column of {@code relation} an item is, or null where it is something else. */
    private static String columnRead(final String item, final Table relation, final List<Table> tables,
                                     final Map<String, Table> aliases) {
        if (item == null || relation == null) {
            return null;
        }
        final Expression parsed;
        try {
            parsed = ExpressionEvaluator.parse(item);
        } catch (final RuntimeException noExpression) {
            return null;
        }
        if (!(parsed instanceof ColumnReferenceExpression)) {
            return null;
        }
        final ColumnReferenceExpression column = (ColumnReferenceExpression) parsed;
        if (column.isQualified()) {
            final Table named = aliases.get(column.getTableName());
            if (named != null ? named != relation : tables.size() > 1) {
                return null;
            }
        } else {
            for (final Table table : tables) {
                if (table != relation && table.hasColumn(column.getColumnName())) {
                    return null;
                }
            }
        }
        final int index = relation.getColumnIndex(column.getColumnName());
        return index < 0 ? null : relation.columnsView().get(index).getName();
    }

    /** The names of a relation's columns, in order. */
    static List<String> namesOf(final List<TableColumn> columns) {
        final List<String> names = new ArrayList<>();
        for (final TableColumn column : columns) {
            names.add(column.getName());
        }
        return names;
    }

    /** The names of a result's columns, in order. */
    static List<String> namesOfResult(final List<ResultSetColumn> columns) {
        final List<String> names = new ArrayList<>();
        for (final ResultSetColumn column : columns) {
            names.add(column.getName());
        }
        return names;
    }
}
