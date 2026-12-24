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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;

/**
 * Draws a chunk's {@link ChunkBounds} from its rows' values of one column, taken one by one in any order.
 */
public final class ChunkBoundsDraft {

    private final int column;
    private int rows;
    private int nulls;
    private Object first;
    private boolean same = true;
    private ChunkValueKind kind = ChunkValueKind.NONE;
    private Object least;
    private Object greatest;

    /**
     * @param column the position of the column the values are of
     */
    public ChunkBoundsDraft(final int column) {
        this.column = column;
    }

    /**
     * Takes one row's value.
     *
     * @param value the value, or null
     */
    public void add(final Object value) {
        rows++;
        if (value == null) {
            nulls++;
            return;
        }
        if (first == null) {
            first = value;
            kind = ChunkBounds.kindOf(value);
            least = value;
            greatest = value;
            return;
        }
        if (same) {
            if (sameValue(first, value)) {
                // The one value met so far again: it is the least and the greatest still.
                return;
            }
            same = false;
        }
        if (kind == ChunkValueKind.OTHER) {
            return;
        }
        if (ChunkBounds.kindOf(value) != kind) {
            kind = ChunkValueKind.OTHER;
            return;
        }
        if (ChunkBounds.order(kind, value, least) < 0) {
            least = value;
        }
        if (ChunkBounds.order(kind, value, greatest) > 0) {
            greatest = value;
        }
    }

    /**
     * The statistics of the values taken.
     *
     * @return the bounds
     */
    public ChunkBounds drawn() {
        final boolean oneValue = rows > 0 && (nulls == rows || nulls == 0 && same);
        final boolean ordered = kind == ChunkValueKind.TEXT || kind == ChunkValueKind.NUMBER;
        final boolean known = first != null && (ordered || oneValue);
        return new ChunkBounds(column, kind, known ? (ordered ? least : first) : null,
            known ? (ordered ? greatest : first) : null, nulls > 0, oneValue);
    }

    /**
     * Whether two values are one wherever they are read: the same object, or two of one plain kind - a text, a
     * number, a boolean, a date or a time - equal as that kind is, a number's scale and a zero's sign included.
     *
     * @param left  a value that is not NULL
     * @param right another
     * @return whether each stands for the other
     */
    public static boolean sameValue(final Object left, final Object right) {
        if (left == right) {
            return true;
        }
        if (left.getClass() != right.getClass()) {
            return false;
        }
        if (left instanceof String || left instanceof Long || left instanceof Integer || left instanceof Short
                || left instanceof Byte || left instanceof Boolean || left instanceof BigDecimal
                || left instanceof BigInteger || left instanceof Double || left instanceof Float
                || left instanceof LocalDateTime || left instanceof LocalDate || left instanceof LocalTime
                || left instanceof OffsetDateTime || left instanceof ZonedDateTime || left instanceof Instant) {
            return left.equals(right);
        }
        return false;
    }
}
