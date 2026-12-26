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

import dev.frostlake.storage.Row;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;
import dev.frostlake.types.UuidType;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * A key that is a text on one side of its equality and a number on the other: {@code =} reads the text as
 * a number, so {@code '01'}, {@code ' 1 '} and {@code '1.0'} are one key beside the number 1. Only a text written in
 * plain digits - a sign, digits, a point among them, blanks around them - is read here. It reads as a number wherever
 * it is compared, where any other text is left to the comparison, which refuses the ones that spell none.
 */
public final class SpelledNumberKeys {

    /** The longest text read here: its value is far inside the range of a NUMBER. */
    private static final int LONGEST = 30;

    private SpelledNumberKeys() {
    }

    /** Whether a key of a type is a text whose digits a number beside it is compared with. */
    static boolean isText(final DataType type) {
        return type instanceof StringType && !(type instanceof UuidType);
    }

    /** Whether a key of a type is a number a text beside it is read for: a NUMBER or a FLOAT, no DECFLOAT. */
    static boolean isNumber(final DataType type) {
        return type instanceof NumericType && !NumericType.isDecfloat(type);
    }

    /**
     * The number a text's plain digits spell.
     *
     * @param text the text
     * @return the number, or null where the text is written any other way
     */
    public static BigDecimal numberOf(final String text) {
        final String trimmed = text.trim();
        final int length = trimmed.length();
        if (length == 0 || length > LONGEST) {
            return null;
        }
        final int start = trimmed.charAt(0) == '+' || trimmed.charAt(0) == '-' ? 1 : 0;
        boolean point = false;
        for (int i = start; i < length; i++) {
            final char c = trimmed.charAt(i);
            if (c == '.' && !point && i > start && i + 1 < length) {
                point = true;
            } else if (c < '0' || c > '9') {
                return null;
            }
        }
        return start == length ? null : new BigDecimal(trimmed);
    }

    /**
     * Whether the marked keys of every row are NULL or a text spelling a number in plain digits.
     *
     * @param rows    the rows, their keys first
     * @param spelled which keys are asked
     * @return whether each of them is
     */
    static boolean allSpelled(final List<Row> rows, final boolean[] spelled) {
        for (final Row row : rows) {
            for (int i = 0; i < spelled.length; i++) {
                final Object value = spelled[i] ? row.getValue(i) : null;
                if (value != null && !(value instanceof String && numberOf((String) value) != null)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Rows whose marked keys are {@link #allSpelled}, with the number in each such text's place.
     *
     * @param rows    the rows, their keys first
     * @param spelled which keys are read as numbers
     * @return the rows read
     */
    static List<Row> read(final List<Row> rows, final boolean[] spelled) {
        final List<Row> read = new ArrayList<>(rows.size());
        for (final Row row : rows) {
            final List<Object> values = new ArrayList<>(row.getValues());
            for (int i = 0; i < spelled.length; i++) {
                if (spelled[i] && values.get(i) != null) {
                    values.set(i, numberOf((String) values.get(i)));
                }
            }
            read.add(new Row(values));
        }
        return read;
    }
}
