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

package dev.frostlake.metastore;

import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.SqlCharStream;

import org.antlr.v4.runtime.Token;

/**
 * A statement's text as the query history lists it: from its first token, where the text opens with comments.
 * {@code /* c *&#47; select 5}, {@code -- c\nselect 5} and {@code // c\nselect 5} are all listed as
 * {@code select 5}, the whitespace about the comments going with them, where a text that opens with whitespace
 * alone keeps it ({@code '   select 5'} is listed as written). A comment after the first token stays
 * (live-verified).
 */
public final class ListedQueryText {

    private ListedQueryText() {
    }

    /**
     * The text as the history lists it.
     *
     * @param text a statement, or several, as written; may be null
     * @return the text from its first token where comments open it, the text itself otherwise
     */
    public static String of(final String text) {
        if (text == null || !opensWithCommentMark(text)) {
            return text;
        }
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(text));
        lexer.removeErrorListeners();
        final Token first = lexer.nextToken();
        if (first == null || first.getType() == Token.EOF || first.getStartIndex() <= 0) {
            return text;
        }
        final int start = text.offsetByCodePoints(0, first.getStartIndex());
        return text.substring(0, start).isBlank() ? text : text.substring(start);
    }

    /** Whether the first character past any whitespace may open a comment, which only the lexer can tell. */
    private static boolean opensWithCommentMark(final String text) {
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (!Character.isWhitespace(c)) {
                return c == '-' || c == '/';
            }
        }
        return false;
    }
}
