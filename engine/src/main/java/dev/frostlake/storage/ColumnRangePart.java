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

import dev.frostlake.values.ValueRange;

import java.math.BigDecimal;
import java.util.List;

/**
 * One chunk's part of an interval a column's numbers span (see {@link ChunkedFactReader}): the least and the
 * greatest number met, each the first met of its value, whether a NULL was met, and whether something was met that
 * leaves the whole interval unknown. Taken value by value, in the rows' order.
 */
public final class ColumnRangePart {

    private BigDecimal least;
    private BigDecimal greatest;
    private boolean holdsNull;
    private boolean unknown;

    /**
     * Takes a number; null takes nothing.
     *
     * @param value the number, or null
     */
    public void include(final BigDecimal value) {
        if (value == null) {
            return;
        }
        if (least == null) {
            least = value;
            greatest = value;
            return;
        }
        // Of two numbers of one value the one met first stands for it, as an interval widened value by value keeps it.
        least = least.min(value);
        greatest = greatest.max(value);
    }

    /** Notes that a NULL was met. */
    public void includeNull() {
        holdsNull = true;
    }

    /** Notes that a value was met that leaves the interval of the whole column unknown. */
    public void includeUnknown() {
        unknown = true;
    }

    /**
     * The interval the parts of a table's chunks span together, and whether one met a NULL: what widening an
     * interval by every value of every chunk in turn answers.
     *
     * @param parts the chunks' parts, in the chunks' order
     * @return the interval, or null where a part met what leaves it unknown
     */
    public static ValueRange whole(final List<ColumnRangePart> parts) {
        ValueRange range = ValueRange.EMPTY;
        boolean anyNull = false;
        for (final ColumnRangePart part : parts) {
            if (part.unknown) {
                return null;
            }
            anyNull |= part.holdsNull;
            if (part.least != null) {
                range = range.including(part.least).including(part.greatest);
            }
        }
        return range.withNullable(anyNull);
    }
}
