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

import dev.frostlake.functions.scalar.ArrayFunctionHelper;
import dev.frostlake.functions.scalar.SharedFunctionHelpers;
import dev.frostlake.storage.ChunkedFactReader;
import dev.frostlake.storage.ColumnFactReader;
import dev.frostlake.storage.ColumnRangePart;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.values.ValueRange;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What a table's rows tell the plan of one column beside its least and greatest value: the days a date column
 * spans, the one value a column holds in every row, whether it holds nothing but NULLs, the numbers a read into a
 * structured column reaches. Each is read from every row; {@link QueryExecutor} asks the table's storage to keep
 * it until the rows are written (see {@code TableStorage#columnFact}), under the text {@link #asked} gives it,
 * asks a transaction that reads its own view of the rows to keep it until the view changes (see
 * {@code TransactionWriteSet#viewFact}), the least and greatest value among them, and reads it afresh from a
 * version read at a point.
 */
final class StoredColumnFacts {

    private StoredColumnFacts() {
    }

    /**
     * What a fact is kept under: its kind, its column and whatever else its answer depends on beside the rows.
     *
     * @param kind   the fact's kind
     * @param column the column's position
     * @param more   what else the answer depends on, or null for nothing
     * @return the text
     */
    static String asked(final String kind, final int column, final String more) {
        return kind + '\u0000' + column + (more == null ? "" : '\u0000' + more);
    }

    /**
     * A read's steps as the text a fact is kept under: a field name, or a mark of its own for every element.
     *
     * @param steps the read's steps from the column
     * @return the text
     */
    static String stepsText(final List<String> steps) {
        final StringBuilder text = new StringBuilder();
        for (final String step : steps) {
            text.append(step == null ? "\u0001" : '\u0002' + step);
        }
        return text.toString();
    }

    /**
     * The least and the greatest day a DATE, TIMESTAMP_NTZ, TIMESTAMP_TZ or TIMESTAMP_LTZ column holds, counted
     * from the epoch; a TIMESTAMP_LTZ's day is the one the session's zone reads its instant on, so the fact is
     * the zone's. Empty for a column of NULLs alone, null where a value is no such date.
     *
     * @param column the column's position
     * @return the reader
     */
    static ColumnFactReader<ValueRange> days(final int column) {
        // Told chunk by chunk where the rows are stored (see ChunkedFactReader): a table written since the days
        // were last asked has the chunks written read, not every row.
        return new ChunkedFactReader<ColumnRangePart, ValueRange>() {
            @Override
            public ColumnRangePart part(final List<Row> rows) {
                final ColumnRangePart part = new ColumnRangePart();
                for (final Row row : rows) {
                    final Object value = column < row.size() ? row.getValue(column) : null;
                    if (value == null) {
                        part.includeNull();
                    } else if (value instanceof LocalDate) {
                        part.include(BigDecimal.valueOf(((LocalDate) value).toEpochDay()));
                    } else if (value instanceof LocalDateTime) {
                        part.include(BigDecimal.valueOf(((LocalDateTime) value).toLocalDate().toEpochDay()));
                    } else if (value instanceof ZonedDateTime) {
                        // A TIMESTAMP_TZ's day is the one its own wall clock tells.
                        part.include(BigDecimal.valueOf(((ZonedDateTime) value).toLocalDate().toEpochDay()));
                    } else if (value instanceof OffsetDateTime) {
                        // A TIMESTAMP_LTZ's day is the one the session's zone reads the instant on.
                        part.include(BigDecimal.valueOf(
                            ((OffsetDateTime) SharedFunctionHelpers.inSessionZone(value)).toLocalDate().toEpochDay()));
                    } else {
                        part.includeUnknown();
                        break;
                    }
                }
                return part;
            }

            @Override
            public ValueRange whole(final List<ColumnRangePart> parts) {
                return ColumnRangePart.whole(parts);
            }

            @Override
            public ValueRange read(final List<Row> rows) {
                return whole(Collections.singletonList(part(rows)));
            }
        };
    }

    /**
     * The one value a column holds in every row, or null for a column whose values differ, one holding a NULL and
     * one with no row.
     *
     * @param column the column's position
     * @return the reader
     */
    static ColumnFactReader<Object> soleValue(final int column) {
        return new ColumnFactReader<Object>() {
            @Override
            public Object read(final List<Row> rows) {
                Object sole = null;
                for (final Row row : rows) {
                    final Object value = column < row.size() ? row.getValue(column) : null;
                    if (value == null || sole != null && !sole.equals(value)) {
                        return null;
                    }
                    sole = value;
                }
                return sole;
            }
        };
    }

    /**
     * The least and the greatest value a column holds and whether one is NULL (see {@code TableStorage#rangeOf}).
     *
     * @param column the column's position
     * @return the reader
     */
    static ColumnFactReader<ValueRange> range(final int column) {
        return new ColumnFactReader<ValueRange>() {
            @Override
            public ValueRange read(final List<Row> rows) {
                return TableStorage.rangeOf(rows, column);
            }
        };
    }

    /**
     * The least and the greatest value a column holds as they order (see {@code TableStorage#boundsOf}).
     *
     * @param column the column's position
     * @return the reader
     */
    static ColumnFactReader<List<Object>> bounds(final int column) {
        return new ColumnFactReader<List<Object>>() {
            @Override
            public List<Object> read(final List<Row> rows) {
                return TableStorage.boundsOf(rows, column);
            }
        };
    }

    /**
     * Whether a column holds nothing but NULLs, or no row at all.
     *
     * @param column the column's position
     * @return the reader
     */
    static ColumnFactReader<Boolean> onlyNulls(final int column) {
        return new ColumnFactReader<Boolean>() {
            @Override
            public Boolean read(final List<Row> rows) {
                for (final Row row : rows) {
                    if (column < row.size() && row.getValue(column) != null) {
                        return Boolean.FALSE;
                    }
                }
                return Boolean.TRUE;
            }
        };
    }

    /**
     * The interval between the least and the greatest number a read of a structured column reaches, and whether
     * it reaches a NULL, something that is no number, or nothing.
     *
     * @param column the column's position
     * @param steps  the read's steps from the column: a field name, or null for every element or MAP value
     * @return the reader
     */
    static ColumnFactReader<ValueRange> leaves(final int column, final List<String> steps) {
        return new ChunkedFactReader<ColumnRangePart, ValueRange>() {
            @Override
            public ColumnRangePart part(final List<Row> rows) {
                final ColumnRangePart part = new ColumnRangePart();
                for (final Row row : rows) {
                    final Object value = column < row.size() ? row.getValue(column) : null;
                    final List<JsonNode> leaves = new ArrayList<>();
                    if (value != null) {
                        collectLeaves(ArrayFunctionHelper.parseNode(value), steps, 0, leaves);
                    }
                    if (value == null || leaves.isEmpty()) {
                        part.includeNull();
                    }
                    for (final JsonNode leaf : leaves) {
                        if (leaf.isNumber()) {
                            part.include(ValueRange.exactOf(leaf.decimalValue()));
                        } else {
                            part.includeNull();
                        }
                    }
                }
                return part;
            }

            @Override
            public ValueRange whole(final List<ColumnRangePart> parts) {
                return ColumnRangePart.whole(parts);
            }

            @Override
            public ValueRange read(final List<Row> rows) {
                return whole(Collections.singletonList(part(rows)));
            }
        };
    }

    /** The nodes a read's steps reach from {@code node}, from the step at {@code at} on. */
    private static void collectLeaves(final JsonNode node, final List<String> steps, final int at,
                                      final List<JsonNode> out) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (at == steps.size()) {
            out.add(node);
            return;
        }
        final String step = steps.get(at);
        if (step != null) {
            collectLeaves(node.get(step), steps, at + 1, out);
            return;
        }
        if (node.isArray() || node.isObject()) {
            for (final JsonNode child : node) {
                collectLeaves(child, steps, at + 1, out);
            }
        }
    }
}
