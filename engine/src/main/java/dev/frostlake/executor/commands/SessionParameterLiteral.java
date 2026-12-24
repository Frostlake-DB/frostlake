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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.SessionParameterCatalog;
import dev.frostlake.executor.SessionParameterRow;
import dev.frostlake.executor.SqlStringLiterals;

import java.math.BigInteger;
import java.util.Locale;

/**
 * The literal ALTER SESSION SET takes for a session parameter whose value arrives as plain text, with nothing to say
 * what kind it is: a connection's settings reach a login so, a driver writing {@code false}, {@code "false"},
 * {@code 3} or {@code "3"} by the type its caller happened to use. The parameter's own kind decides how the text is
 * read:
 *
 * <ul>
 *   <li>a BOOLEAN takes {@code true} or {@code false} in any case;</li>
 *   <li>a NUMBER takes a whole number of 32 bits, a sign before it or none, inside the parameter's range;</li>
 *   <li>a STRING takes the text as it is, where it is a word of the parameter's vocabulary or the parameter has
 *       none.</li>
 * </ul>
 *
 * <p>Text of another shape has no literal, and neither has a name that is no session parameter's: the caller leaves
 * such a setting out instead of running a statement that is bound to be refused.
 */
public final class SessionParameterLiteral {

    private static final BigInteger SMALLEST = BigInteger.valueOf(Integer.MIN_VALUE);
    private static final BigInteger LARGEST = BigInteger.valueOf(Integer.MAX_VALUE);

    private SessionParameterLiteral() {
    }

    /**
     * The literal that sets a session parameter to a value given as text.
     *
     * @param name the parameter's name, in any case
     * @param text the value's text; surrounding blanks count for a STRING only
     * @return the literal as ALTER SESSION SET reads it, or null where the name is no session parameter's or the
     *         parameter does not take the value
     */
    public static String of(final String name, final String text) {
        if (name == null || text == null) {
            return null;
        }
        final String key = name.toUpperCase(Locale.ROOT);
        final SessionParameterRow row = ParameterRegistry.isSessionParameter(key)
            ? SessionParameterCatalog.find(key) : null;
        if (row == null || ParameterRegistry.takesNoValue("SESSION", key)) {
            return null;
        }
        try {
            if ("BOOLEAN".equals(row.getType())) {
                return flag(text.trim());
            }
            if ("NUMBER".equals(row.getType())) {
                return whole(key, text.trim());
            }
            if (!"SEARCH_PATH".equals(key)) {
                // A path's schemas are resolved in the session, by the statement that sets it.
                SessionParameterSettings.requireTaken(key, row.getType(), text, null);
            }
            return SqlStringLiterals.encode(text);
        } catch (final RuntimeException refused) {
            return null;
        }
    }

    /** TRUE or FALSE for the word in any case; null for any other text. */
    private static String flag(final String word) {
        if ("true".equalsIgnoreCase(word)) {
            return "TRUE";
        }
        return "false".equalsIgnoreCase(word) ? "FALSE" : null;
    }

    /** The digits of a whole number of 32 bits that the parameter takes; null for any other text. */
    private static String whole(final String key, final String digits) {
        final BigInteger number;
        try {
            number = new BigInteger(digits);
        } catch (final NumberFormatException unreadable) {
            return null;
        }
        if (number.compareTo(SMALLEST) < 0 || number.compareTo(LARGEST) > 0) {
            return null;
        }
        TaskParameterValues.requireNumber(key, number.longValue());
        return number.toString();
    }
}
