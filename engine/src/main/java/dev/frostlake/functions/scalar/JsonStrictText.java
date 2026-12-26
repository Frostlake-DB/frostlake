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

package dev.frostlake.functions.scalar;

/**
 * Whether a JSON text is written the strict way outside its strings, so that none of the rewritings a lenient text
 * needs (see {@link JsonTypeHelper#parserText}) changes a character of it: told in one pass that stops at the first
 * thing written otherwise. That is a blank other than a space, a tab and the line ends, a hole in an array or a comma
 * before a closing bracket, a number JSON's own grammar does not spell, any word but {@code true}, {@code false} and
 * {@code null}, a name without its quotes, a single quote; and, inside a string, an escaped NUL, which the placeholders of the rewritten words are
 * told by. The text need not be JSON: that its brackets match and its strings are well escaped is the parser's to say.
 */
final class JsonStrictText {

    /** The answer for a text written otherwise. */
    static final int NOT_STRICT = -1;
    /** The answer for a strict text with no number of the next two kinds. */
    static final int PLAIN = 0;
    /** Added where a number is written with an exponent. */
    static final int EXPONENT = 1;
    /** Added where a number has more digits than any number surely held exactly (see {@link JsonNumberRange}). */
    static final int LONG_NUMBER = 2;

    private JsonStrictText() {
    }

    /**
     * Reads a text.
     *
     * @param text the text, or null
     * @return {@link #NOT_STRICT}, or {@link #PLAIN} with what its numbers add
     */
    static int read(final String text) {
        if (text == null) {
            return NOT_STRICT;
        }
        final int length = text.length();
        int found = PLAIN;
        // The last character outside a string that is no blank; a value's is any other than the brackets' and commas'.
        char before = 0;
        int i = 0;
        while (i < length) {
            final char c = text.charAt(i);
            switch (c) {
                case ' ':
                case '\t':
                case '\n':
                case '\r':
                    i++;
                    continue;
                case '"':
                    i = stringEnd(text, i + 1);
                    if (i < 0) {
                        return NOT_STRICT;
                    }
                    break;
                case ',':
                    if (before == ',' || before == '[' || before == '{' || before == ':' || before == 0) {
                        return NOT_STRICT;
                    }
                    i++;
                    break;
                case ']':
                case '}':
                    if (before == ',') {
                        return NOT_STRICT;
                    }
                    i++;
                    break;
                case ':':
                    if (before != '"') {
                        return NOT_STRICT;
                    }
                    i++;
                    break;
                case '[':
                case '{':
                    i++;
                    break;
                case 't':
                    i = wordEnd(text, i, "true");
                    break;
                case 'f':
                    i = wordEnd(text, i, "false");
                    break;
                case 'n':
                    i = wordEnd(text, i, "null");
                    break;
                default:
                    final int number = numberEnd(text, i);
                    if (number < 0) {
                        return NOT_STRICT;
                    }
                    found |= kindOf(text, i, number);
                    i = number;
                    break;
            }
            if (i < 0) {
                return NOT_STRICT;
            }
            before = c;
        }
        return found;
    }

    /**
     * Where the string whose first character is at {@code from} ends, past its quote; -1 where it does not, or holds an
     * escaped NUL.
     */
    private static int stringEnd(final String text, final int from) {
        int i = from;
        while (i < text.length()) {
            final char c = text.charAt(i);
            if (c == '"') {
                return i + 1;
            }
            if (c == '\\') {
                if (text.startsWith("u0000", i + 1)) {
                    return -1;
                }
                i++;
            }
            i++;
        }
        return -1;
    }

    /** Where a word ends that must stand alone, or -1. */
    private static int wordEnd(final String text, final int from, final String word) {
        final int end = from + word.length();
        return text.startsWith(word, from) && endsToken(text, end) ? end : -1;
    }

    /** Where the number that starts at {@code from} ends by JSON's grammar, or -1 where none stands there alone. */
    private static int numberEnd(final String text, final int from) {
        int i = text.charAt(from) == '-' ? from + 1 : from;
        final int whole = i;
        i = digitsEnd(text, i);
        if (i == whole || i > whole + 1 && text.charAt(whole) == '0') {
            return -1;
        }
        if (i < text.length() && text.charAt(i) == '.') {
            final int fraction = i + 1;
            i = digitsEnd(text, fraction);
            if (i == fraction) {
                return -1;
            }
        }
        if (i < text.length() && (text.charAt(i) == 'e' || text.charAt(i) == 'E')) {
            i++;
            if (i < text.length() && (text.charAt(i) == '+' || text.charAt(i) == '-')) {
                i++;
            }
            final int exponent = i;
            i = digitsEnd(text, exponent);
            if (i == exponent) {
                return -1;
            }
        }
        return endsToken(text, i) ? i : -1;
    }

    private static int digitsEnd(final String text, final int from) {
        int i = from;
        while (i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
            i++;
        }
        return i;
    }

    private static int kindOf(final String text, final int from, final int to) {
        int kind = to - from > JsonNumberRange.MAX_DIGITS ? LONG_NUMBER : PLAIN;
        for (int i = from; i < to; i++) {
            if (text.charAt(i) == 'e' || text.charAt(i) == 'E') {
                kind |= EXPONENT;
            }
        }
        return kind;
    }

    /** Whether a token may end before {@code at}: at the text's end, a blank, a comma or a closing bracket. */
    private static boolean endsToken(final String text, final int at) {
        if (at >= text.length()) {
            return true;
        }
        switch (text.charAt(at)) {
            case ' ':
            case '\t':
            case '\n':
            case '\r':
            case ',':
            case ']':
            case '}':
                return true;
            default:
                return false;
        }
    }
}
