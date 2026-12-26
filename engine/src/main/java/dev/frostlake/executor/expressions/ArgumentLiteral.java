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

import dev.frostlake.executor.IntegerLiteralRange;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.types.DecimalText;
import dev.frostlake.types.NumericLiteralTypes;
import java.math.BigDecimal;

/**
 * The first literal of an argument written as SQL text ({@code 12}, {@code (-1.5)::NUMBER(10,2)}, {@code 'ab'},
 * {@code TO_DATE('2024-01-31', 'YYYY-MM-DD')}), and the text around it: what differs from one call of a SQL function
 * to the next, told from what stays (see {@link SqlBodyTemplate}).
 */
final class ArgumentLiteral {

    /** A text holding no literal this class reads: the whole of it is what stays. */
    private static final int NONE = 0;

    private static final int NUMBER = 1;

    private static final int STRING = 2;

    private static final int BINARY = 3;

    private final String text;

    private final int kind;

    private final int start;

    private final int end;

    private ArgumentLiteral(final String text, final int kind, final int start, final int end) {
        this.text = text;
        this.kind = kind;
        this.start = start;
        this.end = end;
    }

    /**
     * Reads an argument's text.
     *
     * @param text the text
     * @return its literal, or null for a text whose literal is not told apart: one spanning lines, or holding
     *     characters outside the basic plane, whose places are not counted as the text's are
     */
    static ArgumentLiteral of(final String text) {
        final int digits = text.startsWith("(-") ? 2 : 0;
        if (digits < text.length() && isDigit(text.charAt(digits))) {
            return new ArgumentLiteral(text, NUMBER, digits, numberEnd(text, digits));
        }
        final int quote = text.indexOf('\'');
        if (quote < 0) {
            return new ArgumentLiteral(text, NONE, 0, 0);
        }
        final int end = stringEnd(text, quote);
        if (end < 0) {
            return null;
        }
        final boolean hex = quote == 1 && text.charAt(0) == 'X';
        return new ArgumentLiteral(text, hex ? BINARY : STRING, hex ? quote - 1 : quote, end);
    }

    private static boolean isDigit(final char c) {
        return c >= '0' && c <= '9';
    }

    /** One past a number's last character: its digits, its fraction and its exponent. */
    private static int numberEnd(final String text, final int start) {
        int at = start;
        while (at < text.length()) {
            final char c = text.charAt(at);
            final boolean sign = (c == '-' || c == '+') && at > start && text.charAt(at - 1) == 'E';
            if (!isDigit(c) && c != '.' && c != 'E' && !sign) {
                break;
            }
            at++;
        }
        return at;
    }

    /** One past a string's closing quote, or -1 for one that is not told apart. */
    private static int stringEnd(final String text, final int quote) {
        int at = quote + 1;
        while (at < text.length()) {
            final char c = text.charAt(at);
            if (c == '\n' || c == '\r' || c == 0 || Character.isSurrogate(c)) {
                return -1;
            }
            if (c == '\\') {
                at++;
                if (at < text.length() && (text.charAt(at) == '\n' || text.charAt(at) == '\r'
                        || Character.isSurrogate(text.charAt(at)))) {
                    return -1;
                }
            } else if (c == '\'') {
                if (at + 1 >= text.length() || text.charAt(at + 1) != '\'') {
                    return at + 1;
                }
                at++;
            }
            at++;
        }
        return -1;
    }

    /** Whether the text holds a literal that differs from call to call. */
    boolean isLiteral() {
        return kind != NONE;
    }

    /** Where the literal starts in the text. */
    int start() {
        return start;
    }

    /** The whole text. */
    String text() {
        return text;
    }

    /** What texts written alike but for their literal have in common, cheaply told. */
    int lengthKey() {
        return text.length() * 31 + (end - start) * 7 + kind;
    }

    /**
     * Whether another text is this one but for the literal's characters: of the same length, its literal of the same
     * kind at the same place, a whole number where this one is.
     *
     * @param other the other text
     * @return whether they are written alike
     */
    boolean isWrittenAs(final ArgumentLiteral other) {
        return kind == other.kind && start == other.start && end == other.end
            && text.length() == other.text.length()
            && text.regionMatches(0, other.text, 0, start)
            && text.regionMatches(end, other.text, end, text.length() - end)
            && (kind != NUMBER || isWhole() == other.isWhole());
    }

    private boolean isWhole() {
        for (int i = start; i < end; i++) {
            if (!isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The literal as the parser reads it, without its place.
     *
     * @return the literal, or null for one the parser refuses
     */
    LiteralExpression value() {
        final String written = text.substring(start, end);
        if (kind == STRING) {
            return new LiteralExpression(SqlStringLiterals.decode(written), LiteralType.STRING);
        }
        if (kind == BINARY) {
            return new LiteralExpression(BinaryLiteralText.decode(written), LiteralType.BINARY);
        }
        return isWhole() ? integer(written) : decimal(written);
    }

    /**
     * A whole number as the parser reads it.
     *
     * @param written the digits
     * @return the literal, or null for one of more digits than a number holds
     */
    static LiteralExpression integer(final String written) {
        if (IntegerLiteralRange.isOutOfRange(written)) {
            return null;
        }
        try {
            return new LiteralExpression(Long.parseLong(written), LiteralType.INTEGER);
        } catch (final NumberFormatException tooWide) {
            // An integer wider than a long: a NUMBER(38,0) holds up to 38 digits, so it is kept exactly.
            return new LiteralExpression(DecimalText.parse(written), LiteralType.DECIMAL);
        }
    }

    /**
     * A number with a point or an exponent as the parser reads it: exact, or the DOUBLE it is where it needs more
     * than thirty-eight digits, a magnitude the spelling without a point is refused for.
     *
     * @param written the number
     * @return the literal
     */
    static LiteralExpression decimal(final String written) {
        final BigDecimal exact = NumericLiteralTypes.exactValue(written);
        return NumericLiteralTypes.exceedsExactRange(exact)
            ? new LiteralExpression(Double.valueOf(exact.doubleValue()), LiteralType.DECIMAL)
            : new LiteralExpression(exact, LiteralType.DECIMAL);
    }
}
