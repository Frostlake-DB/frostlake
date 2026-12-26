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
import org.antlr.v4.runtime.TokenStream;

/**
 * Words a clause is written with that the lexer keeps as plain names, because each one may also name a column:
 * {@code GRAPH} and {@code RUN} of {@code EXECUTE TASK … RETRY GRAPH RUN GROUP}, {@code INSERT_ONLY} of
 * {@code CREATE STREAM}, and a key constraint's {@code MATCH}, {@code SIMPLE}, {@code PARTIAL},
 * {@code DEFERRABLE}, {@code INITIALLY}, {@code DEFERRED} and {@code VALIDATE}. A parse predicate reads the word
 * off the token ahead, so the clause is recognised without the word becoming a keyword.
 */
public final class ClauseWords {

    private ClauseWords() {
    }

    /**
     * Whether a token is the unquoted word, in any letter case.
     *
     * @param token the token ahead
     * @param word  the word, upper case
     * @return whether the token spells the word
     */
    public static boolean isWord(final Token token, final String word) {
        return token != null && token.getType() == FrostlakeParser.IDENTIFIER && word.equalsIgnoreCase(token.getText());
    }

    /**
     * Whether two tokens open an option no routine has: a quoted name, or a plain word that is none of the options
     * written as plain words, and an equals sign.
     *
     * @param word   the token ahead
     * @param equals the token after it
     * @return whether they open such an option
     */
    public static boolean opensUnknownRoutineOption(final Token word, final Token equals) {
        if (word == null || equals == null || equals.getType() != FrostlakeParser.EQ) {
            return false;
        }
        return word.getType() == FrostlakeParser.QUOTED_IDENTIFIER
            || word.getType() == FrostlakeParser.IDENTIFIER && !isWord(word, "TARGET_PATH")
                && !isWord(word, "ARTIFACT_REPOSITORY") && !isWord(word, "ARTIFACT_REPOSITORY_PACKAGES");
    }

    /**
     * Whether a token opens a clause of a semantic view's query: METRICS, DIMENSIONS or FACTS.
     *
     * @param token the token ahead
     * @return whether the token spells one of the three words
     */
    public static boolean opensSemanticClause(final Token token) {
        return isWord(token, "METRICS") || isWord(token, "DIMENSIONS") || isWord(token, "FACTS");
    }

    /**
     * Whether the ALTER being read, the last one at or before the token ahead, is one of a table: {@code ALTER TABLE}
     * or {@code ALTER ICEBERG TABLE}. The answer depends on the statement alone, so it is the same wherever in it the
     * parser asks.
     *
     * @param tokens the tokens being read
     * @return whether the statement alters a table
     */
    public static boolean altersATable(final TokenStream tokens) {
        for (int at = tokens.index(); at >= 0; at--) {
            if (tokens.get(at).getType() == FrostlakeParser.ALTER) {
                int next = at + 1;
                while (next < tokens.size() && (tokens.get(next).getChannel() != Token.DEFAULT_CHANNEL
                        || tokens.get(next).getType() == FrostlakeParser.ICEBERG)) {
                    next++;
                }
                return next < tokens.size() && tokens.get(next).getType() == FrostlakeParser.TABLE;
            }
        }
        return false;
    }
}
