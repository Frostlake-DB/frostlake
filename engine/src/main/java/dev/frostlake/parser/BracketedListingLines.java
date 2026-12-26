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

package dev.frostlake.parser;

import org.antlr.v4.runtime.Token;

import java.util.ArrayList;
import java.util.List;

/**
 * The lines of a stage's LIST written in the parentheses a query or a value is read in. The word reads as a name
 * there, so the stage after it is what is refused, and the closing parenthesis is not named after it (all
 * live-verified):
 *
 * <pre>
 *   WITH c AS (LIST @s) SELECT …      '@s'
 *   SELECT 1 IN (LIST @s)             '@s'
 *   SELECT (LIST @s)                  '@s', then '@s' again
 * </pre>
 *
 * After a FROM the word itself is refused, see {@link StatementWordInFromLines}.
 */
final class BracketedListingLines {

    private BracketedListingLines() {
    }

    /**
     * @param spoken the text's default-channel tokens, end of input included
     * @param fault  the index of the first offending token
     * @return the lines, or null for any other fault
     */
    static List<String> lines(final List<Token> spoken, final int fault) {
        final int word = typeAt(spoken, fault) == FrostlakeLexer.LIST ? fault : fault - 1;
        if (word < 2 || typeAt(spoken, word) != FrostlakeLexer.LIST
                || typeAt(spoken, word - 1) != FrostlakeLexer.LPAREN || !opensStage(spoken, word + 1)) {
            return null;
        }
        final int reads = typeAt(spoken, word - 2);
        final boolean item = reads == FrostlakeLexer.SELECT;
        if (!item && reads != FrostlakeLexer.IN
                && (reads != FrostlakeLexer.AS || typeAt(spoken, 0) != FrostlakeLexer.WITH)) {
            return null;
        }
        final List<String> lines = new ArrayList<>();
        lines.add(SyntaxErrorListener.sentence(spoken.get(word + 1)));
        if (item) {
            lines.add(lines.get(0));
        }
        return lines;
    }

    /** Whether a stage's location stands at an index: an '@' or a token that opens with one. */
    private static boolean opensStage(final List<Token> spoken, final int index) {
        return index < spoken.size() && spoken.get(index).getText().startsWith("@");
    }

    private static int typeAt(final List<Token> spoken, final int index) {
        return index < 0 || index >= spoken.size() ? Token.INVALID_TYPE : spoken.get(index).getType();
    }
}
