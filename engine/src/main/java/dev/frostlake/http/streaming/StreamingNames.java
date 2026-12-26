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

package dev.frostlake.http.streaming;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The names a streaming request carries in its address. Each is read as SQL reads an identifier: a plain name in any
 * case names the object whose name is its upper case, and a name wrapped in double quotes names the object spelled
 * exactly so, a doubled quote inside standing for one.
 */
public final class StreamingNames {

    /** What a table's default pipe is named after the table: {@code <TABLE>-STREAMING} (documented). */
    public static final String DEFAULT_PIPE_SUFFIX = "-STREAMING";

    /** The channel every streaming pipe has without its being opened (documented). */
    public static final String ELASTIC = "ELASTIC";

    private StreamingNames() {
    }

    /**
     * One part of a request's path, percent-decoded.
     *
     * @param raw the part as it stands in the address
     * @return the text it encodes
     */
    public static String decoded(final String raw) {
        try {
            // A plus sign in a path stands for itself; only a query reads it as a space.
            return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (final IllegalArgumentException malformed) {
            throw StreamingRefusal.badRequest("Malformed path near '" + raw + "'.");
        }
    }

    /**
     * The object name a written name stands for.
     *
     * @param written the name as the request gives it
     * @return the name as the catalog spells it
     */
    public static String canonical(final String written) {
        if (written.length() >= 2 && written.charAt(0) == '"' && written.charAt(written.length() - 1) == '"') {
            return written.substring(1, written.length() - 1).replace("\"\"", "\"");
        }
        return written.toUpperCase(Locale.ROOT);
    }

    /**
     * The pipe a written name stands for. A default pipe's name is its table's with {@code -STREAMING} after it, so
     * the default pipe of a table whose name is spelled in quotes is written with the quotes around the table's
     * part alone - {@code "myTable"-STREAMING}, as the streaming SDK writes it - or around the whole.
     *
     * @param written the name as the request gives it
     * @return the pipe's name as the catalog would spell it
     */
    public static String canonicalPipe(final String written) {
        final int suffixAt = written.length() - DEFAULT_PIPE_SUFFIX.length();
        if (suffixAt >= 2 && written.charAt(0) == '"' && written.charAt(suffixAt - 1) == '"'
                && written.regionMatches(true, suffixAt, DEFAULT_PIPE_SUFFIX, 0, DEFAULT_PIPE_SUFFIX.length())) {
            return canonical(written.substring(0, suffixAt)) + DEFAULT_PIPE_SUFFIX;
        }
        return canonical(written);
    }

    /**
     * A catalog name written so that SQL reads exactly it.
     *
     * @param canonical the name as the catalog spells it
     * @return the name in double quotes
     */
    public static String quoted(final String canonical) {
        return '"' + canonical.replace("\"", "\"\"") + '"';
    }

    /**
     * The table whose default pipe a pipe name is.
     *
     * @param pipe the pipe's name as the catalog would spell it
     * @return the table's name, or null where the name is no default pipe's
     */
    public static String defaultPipeTable(final String pipe) {
        if (pipe.length() > DEFAULT_PIPE_SUFFIX.length() && pipe.endsWith(DEFAULT_PIPE_SUFFIX)) {
            return pipe.substring(0, pipe.length() - DEFAULT_PIPE_SUFFIX.length());
        }
        return null;
    }

    /**
     * A text as a SQL string literal.
     *
     * @param text the text
     * @return the literal, its quotes and backslashes escaped
     */
    public static String literal(final String text) {
        final StringBuilder out = new StringBuilder(text.length() + 16);
        appendLiteral(out, text);
        return out.toString();
    }

    /**
     * Writes a text as a SQL string literal.
     *
     * @param out  where it is written
     * @param text the text
     */
    public static void appendLiteral(final StringBuilder out, final String text) {
        out.append('\'');
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '\'') {
                out.append("''");
            } else if (c == '\\') {
                out.append("\\\\");
            } else {
                out.append(c);
            }
        }
        out.append('\'');
    }
}
