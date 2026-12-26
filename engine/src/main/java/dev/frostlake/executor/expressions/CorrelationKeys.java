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

package dev.frostlake.executor.expressions;

import dev.frostlake.types.DecimalText;
import dev.frostlake.values.BinaryValue;
import dev.frostlake.values.VariantValue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * The kinds of correlation key a hash settles, where equality is the value's own and no conversion takes part:
 * numbers, compared numerically and scale-insensitively ({@code 5}, {@code 5L} and {@code 5.0} are one key) - a FLOAT
 * beside an exact number of more digits than a double tells apart is compared as a double, which no hash settles, so
 * those two are kinds of their own (see {@link #common}) -, texts by
 * their characters, DATE, TIME, TIMESTAMP_NTZ and BOOLEAN values by their values, TIMESTAMP_LTZ and TIMESTAMP_TZ
 * values by the instant they name, whatever offset spells it, and BINARY values by their bytes. Two keys of
 * different kinds compare by converting one, so a column whose members are of more than one kind, or of another
 * kind, is left to the comparison itself. A VARIANT that holds a plain string or an exact number is that text or
 * number here.
 */
final class CorrelationKeys {

    /** An exact number a double holds every digit of: it has one key with the FLOAT that equals it. */
    private static final String NUMBER = "NUMBER";
    /** An exact number of more digits than that. */
    private static final String WIDE_NUMBER = "WIDE_NUMBER";
    private static final String FLOAT = "FLOAT";
    /** How many decimal digits a double tells apart. */
    private static final int DOUBLE_DIGITS = 15;
    private static final long WITHIN_DOUBLE_DIGITS = 1_000_000_000_000_000L;

    private CorrelationKeys() {
    }

    /**
     * A value's kind as a hash compares it, or null for a value of no such kind. A VARIANT that holds a plain string
     * is a text, equal to a text and to another such VARIANT by its content, and one that holds an exact number an
     * exact number; one that holds anything else - a FLOAT, a boolean, a JSON null, an array, an object, a DATE - is
     * compared as {@code =} compares it and has none.
     *
     * @param value the value, not NULL
     * @return the kind, or null
     */
    static String kindOf(final Object value) {
        if (value instanceof Number) {
            return numberKind((Number) value);
        }
        if (value instanceof VariantValue) {
            if (PreparedInSet.plainText(value) != null) {
                return "TEXT";
            }
            final Number exact = PreparedInSet.exactNumber(value);
            return exact == null ? null : numberKind(exact);
        }
        if (value instanceof String) {
            return "TEXT";
        }
        if (value instanceof LocalDate) {
            return "DATE";
        }
        if (value instanceof LocalDateTime) {
            return "TIMESTAMP";
        }
        if (value instanceof LocalTime) {
            return "TIME";
        }
        if (value instanceof OffsetDateTime || value instanceof ZonedDateTime) {
            return "INSTANT";
        }
        if (value instanceof BinaryValue) {
            return "BINARY";
        }
        return value instanceof Boolean ? "BOOLEAN" : null;
    }

    private static String numberKind(final Number value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            final long whole = value.longValue();
            return whole < WITHIN_DOUBLE_DIGITS && whole > -WITHIN_DOUBLE_DIGITS ? NUMBER : WIDE_NUMBER;
        }
        if (value instanceof Double || value instanceof Float) {
            return Double.isFinite(value.doubleValue()) ? FLOAT : null;
        }
        return DecimalText.parse(value.toString()).stripTrailingZeros().precision() <= DOUBLE_DIGITS
            ? NUMBER : WIDE_NUMBER;
    }

    /**
     * The kind of a column that holds values of two kinds, or null where no hash settles the two together.
     *
     * @param one   a kind {@link #kindOf} names
     * @param other another
     * @return the kind holding both, or null
     */
    static String common(final String one, final String other) {
        if (one.equals(other)) {
            return one;
        }
        if (NUMBER.equals(one) && (FLOAT.equals(other) || WIDE_NUMBER.equals(other))) {
            return other;
        }
        return NUMBER.equals(other) && (FLOAT.equals(one) || WIDE_NUMBER.equals(one)) ? one : null;
    }

    /**
     * A key's canonical form: equal keys of one kind have one form.
     *
     * @param values the key's values, each of a kind {@link #kindOf} names
     * @return the form
     */
    static List<String> canonical(final List<Object> values) {
        final List<String> form = new ArrayList<>(values.size());
        for (final Object value : values) {
            form.add(formOf(value));
        }
        return form;
    }

    /**
     * One value's canonical form: a number's numeric key, an instant's UTC spelling, a binary's hex digits, and for
     * a VARIANT the form of the text or number it holds.
     */
    private static String formOf(final Object value) {
        if (value instanceof VariantValue) {
            final String text = PreparedInSet.plainText(value);
            return text != null ? text : numericKey(PreparedInSet.exactNumber(value));
        }
        if (value instanceof Number) {
            return numericKey(value);
        }
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).toInstant().toString();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toInstant().toString();
        }
        return value instanceof BinaryValue ? ((BinaryValue) value).toHex() : value.toString();
    }

    /** Canonical key for numeric equality, or null for values BigDecimal can't parse (NaN/Infinity). */
    private static String numericKey(final Object number) {
        try {
            return DecimalText.parse(number.toString()).stripTrailingZeros().toPlainString();
        } catch (final NumberFormatException e) {
            return null;
        }
    }
}
