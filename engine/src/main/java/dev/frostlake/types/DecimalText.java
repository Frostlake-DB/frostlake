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

package dev.frostlake.types;

import java.math.BigDecimal;

/**
 * A number as a conversion reads it from text: ASCII digits alone. Java's {@code BigDecimal} and
 * {@code Character.digit} read any Unicode decimal digit - Arabic-Indic, fullwidth, Devanagari - where the
 * account's conversions read the ASCII ones: TO_NUMBER refuses a forty-eight written in Arabic-Indic digits as
 * {@code Numeric value '...' is not recognized}, a cast to a number is that conversion (Snowflake's CAST
 * documentation), and a hexadecimal input is {@code 0-9} and {@code A-F}.
 */
public final class DecimalText {

    /** The last ASCII character. */
    private static final char LAST_ASCII = 0x7F;

    private DecimalText() {
    }

    /**
     * The number a text spells.
     *
     * @param text the text, trimmed as its caller trims it
     * @return the number
     * @throws NumberFormatException when the text spells none, any character outside ASCII included; for one
     *     outside ASCII its message is the conversion's refusal
     */
    public static BigDecimal parse(final String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > LAST_ASCII) {
                throw new NumberFormatException("Numeric value '" + text + "' is not recognized");
            }
        }
        return new BigDecimal(text);
    }

    /**
     * The number a text spells, or null where {@link #parse} refuses it: a failure costs no exception, as it does for
     * the many texts read in case they spell a number.
     *
     * @param text the text, trimmed as its caller trims it
     * @return the number, or null
     */
    public static BigDecimal spelled(final String text) {
        if (!spellsDecimal(text)) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (final NumberFormatException exponentOutOfRange) {
            return null;
        }
    }

    /**
     * Whether a text has the form a decimal number is written in: a sign, ASCII digits with at most one point among
     * them, and an exponent of ASCII digits after {@code e} or {@code E} and a sign.
     */
    private static boolean spellsDecimal(final String text) {
        final int length = text.length();
        int i = 0;
        if (i < length && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
            i++;
        }
        int digits = 0;
        while (i < length && isAsciiDigit(text.charAt(i))) {
            i++;
            digits++;
        }
        if (i < length && text.charAt(i) == '.') {
            i++;
            while (i < length && isAsciiDigit(text.charAt(i))) {
                i++;
                digits++;
            }
        }
        if (digits == 0) {
            return false;
        }
        if (i < length && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            i++;
            if (i < length && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
                i++;
            }
            int exponentDigits = 0;
            while (i < length && isAsciiDigit(text.charAt(i))) {
                i++;
                exponentDigits++;
            }
            if (exponentDigits == 0) {
                return false;
            }
        }
        return i == length;
    }

    private static boolean isAsciiDigit(final char c) {
        return c >= '0' && c <= '9';
    }

    /**
     * The value of a hexadecimal digit: {@code 0-9}, {@code a-f} and {@code A-F} alone.
     *
     * @param c the character
     * @return its value, or -1 when it is no ASCII hexadecimal digit
     */
    public static int hexDigit(final char c) {
        return c <= LAST_ASCII ? Character.digit(c, 16) : -1;
    }
}
