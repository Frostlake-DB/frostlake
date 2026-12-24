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

/**
 * Whether {@link Double#parseDouble(String)} reads a text, asked of its characters: that method answers a text that
 * spells no number with an exception, which a reader of many texts — a join bucketing a column of identifiers —
 * must not pay for each of them.
 *
 * <p>The texts it reads, after an optional sign: {@code NaN}; {@code Infinity}; decimal digits with at most one
 * point among them and at least one digit, then an optional exponent of {@code e} or {@code E}, an optional sign
 * and at least one digit; or a hexadecimal number, {@code 0x} or {@code 0X}, hexadecimal digits with at most one
 * point among them and at least one digit, and its binary exponent of {@code p} or {@code P}, an optional sign and
 * at least one decimal digit, which is not optional. One of {@code f}, {@code F}, {@code d} and {@code D} may end
 * a decimal or a hexadecimal number. Leading and trailing characters up to the blank are not part of the text.
 */
public final class JavaDoubleText {

    private JavaDoubleText() {
    }

    /**
     * Whether {@link Double#parseDouble(String)} reads the text.
     *
     * @param raw the text
     * @return true when that method answers a double for it, false when it throws
     */
    public static boolean reads(final String raw) {
        final String text = raw.trim();
        final int length = text.length();
        int i = 0;
        if (i < length && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
            i++;
        }
        if (i >= length) {
            return false;
        }
        final char first = text.charAt(i);
        if (first == 'N') {
            return length - i == 3 && text.startsWith("NaN", i);
        }
        if (first == 'I') {
            return length - i == 8 && text.startsWith("Infinity", i);
        }
        if (first == '0' && i + 1 < length && (text.charAt(i + 1) == 'x' || text.charAt(i + 1) == 'X')) {
            return readsHexadecimal(text, i + 2);
        }
        boolean digit = false;
        boolean point = false;
        while (i < length) {
            final char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digit = true;
            } else if (c == '.' && !point) {
                point = true;
            } else {
                break;
            }
            i++;
        }
        if (!digit || i < length && text.charAt(i) == '.') {
            return false;
        }
        if (i < length && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            i = afterExponent(text, i + 1);
            if (i < 0) {
                return false;
            }
        }
        return i == length || i == length - 1 && isSuffix(text.charAt(i));
    }

    /** Whether the text from {@code from}, after {@code 0x}, completes a hexadecimal floating-point number. */
    private static boolean readsHexadecimal(final String text, final int from) {
        final int length = text.length();
        int i = from;
        boolean digit = false;
        boolean point = false;
        while (i < length) {
            final char c = text.charAt(i);
            if (c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F') {
                digit = true;
            } else if (c == '.' && !point) {
                point = true;
            } else {
                break;
            }
            i++;
        }
        if (!digit || i >= length || text.charAt(i) != 'p' && text.charAt(i) != 'P') {
            return false;
        }
        i = afterExponent(text, i + 1);
        return i == length || i == length - 1 && isSuffix(text.charAt(i));
    }

    /** The index after an exponent's optional sign and digits starting at {@code from}, or -1 with no digit. */
    private static int afterExponent(final String text, final int from) {
        final int length = text.length();
        int i = from;
        if (i < length && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
            i++;
        }
        final int digitsFrom = i;
        while (i < length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
            i++;
        }
        return i == digitsFrom ? -1 : i;
    }

    private static boolean isSuffix(final char c) {
        return c == 'f' || c == 'F' || c == 'd' || c == 'D';
    }
}
