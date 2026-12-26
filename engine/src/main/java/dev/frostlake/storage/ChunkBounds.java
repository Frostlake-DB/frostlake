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
package dev.frostlake.storage;

import dev.frostlake.values.TextOrder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * The statistics of one column over one chunk of rows: its least and its greatest value, whether a row holds NULL
 * there, and whether every row holds one and the same value. A scan asks them whether the chunk can hold a row a
 * filter on the column keeps; they tell nothing about where in the chunk a value stands.
 *
 * <p>The least and the greatest are known where the values have an order of their own here - all text, all exact
 * numbers, all dates or all timestamps with no zone ({@link #kind()}) - and where every row holds the same value, which is then both. They never change: they
 * are drawn from rows that do not.
 */
public final class ChunkBounds {

    private final int column;
    private final ChunkValueKind kind;
    private final Object least;
    private final Object greatest;
    private final boolean holdsNull;
    private final boolean oneValue;

    ChunkBounds(final int column, final ChunkValueKind kind, final Object least, final Object greatest,
                final boolean holdsNull, final boolean oneValue) {
        this.column = column;
        this.kind = kind;
        this.least = least;
        this.greatest = greatest;
        this.holdsNull = holdsNull;
        this.oneValue = oneValue;
    }

    /** The position of the column the statistics are of. */
    public int column() {
        return column;
    }

    /** What the column's values in the chunk are. */
    public ChunkValueKind kind() {
        return kind;
    }

    /**
     * The least value the column holds in the chunk.
     *
     * @return the value; null where the values have no order here and are not all one value, and where all are NULL
     */
    public Object least() {
        return least;
    }

    /**
     * The greatest value the column holds in the chunk.
     *
     * @return the value; null where the values have no order here and are not all one value, and where all are NULL
     */
    public Object greatest() {
        return greatest;
    }

    /** Whether a row of the chunk holds NULL in the column. */
    public boolean holdsNull() {
        return holdsNull;
    }

    /**
     * Whether every row of the chunk holds one and the same value in the column - NULL in every row counts - so
     * that whatever reads the column and nothing else of a row answers for each row what it answers for one.
     *
     * @return whether the column is one value over the chunk
     */
    public boolean isOneValue() {
        return oneValue;
    }

    /**
     * Whether the values have an order of their own here and none is NULL: the least and the greatest then bound
     * every row's value.
     *
     * @return whether every row's value lies between {@link #least()} and {@link #greatest()}
     */
    public boolean isBounded() {
        return !holdsNull && least != null && (kind == ChunkValueKind.TEXT || kind == ChunkValueKind.NUMBER);
    }

    /**
     * Two values of one kind in order: texts as texts compare, exact numbers by value, dates and timestamps in time.
     *
     * @param kind  a kind that {@link ChunkValueKind#isOrdered has an order}
     * @param left  a value of the kind
     * @param right another
     * @return negative, zero or positive as the left one is less than, equal to or greater than the right one
     */
    public static int order(final ChunkValueKind kind, final Object left, final Object right) {
        if (kind == ChunkValueKind.TEXT) {
            return TextOrder.compare((String) left, (String) right);
        }
        if (kind == ChunkValueKind.DATE) {
            return ((LocalDate) left).compareTo((LocalDate) right);
        }
        if (kind == ChunkValueKind.TIMESTAMP) {
            return ((LocalDateTime) left).compareTo((LocalDateTime) right);
        }
        if (left instanceof BigDecimal || right instanceof BigDecimal) {
            return decimal(left).compareTo(decimal(right));
        }
        return Long.compare(((Number) left).longValue(), ((Number) right).longValue());
    }

    /**
     * The kind a value is of.
     *
     * @param value a value that is not NULL
     * @return TEXT for a text, NUMBER for an exact number in a carrier a column stores, DATE for a date and TIMESTAMP for
     *         a timestamp with no zone, each of a year written with four digits, OTHER for anything else
     */
    public static ChunkValueKind kindOf(final Object value) {
        if (value instanceof String) {
            return ChunkValueKind.TEXT;
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte
                || value instanceof BigDecimal) {
            return ChunkValueKind.NUMBER;
        }
        // A year of more digits, or before 0, is compared by its text and not in time.
        if (value instanceof LocalDate && hasFourDigits(((LocalDate) value).getYear())) {
            return ChunkValueKind.DATE;
        }
        if (value instanceof LocalDateTime && hasFourDigits(((LocalDateTime) value).getYear())) {
            return ChunkValueKind.TIMESTAMP;
        }
        return ChunkValueKind.OTHER;
    }

    private static boolean hasFourDigits(final int year) {
        return year >= 0 && year <= 9999;
    }

    private static BigDecimal decimal(final Object value) {
        return value instanceof BigDecimal ? (BigDecimal) value : BigDecimal.valueOf(((Number) value).longValue());
    }
}
