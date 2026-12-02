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

import java.util.ArrayList;
import java.util.List;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.IntervalSet;

/**
 * What the account reports for a session SET whose single name its '=' does not follow: the one token after the name,
 * whatever it is — the end of the statement included — and nothing more of that statement; the statements after it
 * are read as written (all live-verified):
 *
 * <pre>
 *   SET x                       '&lt;EOF&gt;'
 *   SET x 1                     '1'
 *   SET x (1) = 2; SELECT 1 x y '(', then the later 'y'
 *   SET x, y = 1                ','
 *   SELECT 1 +; SET x (1)       the ';' of the first statement, then '('
 *   SET ()                      ')', then '&lt;EOF&gt;'
 * </pre>
 */
final class SetNameTailLines {

    private static final IntervalSet WORDS =
        FrostlakeParser._ATN.nextTokens(FrostlakeParser._ATN.ruleToStartState[FrostlakeParser.RULE_identifier]);

    /** A statement no parse refuses, put where the refused statement stood. */
    private static final String FILLER = "COMMIT";

    private SetNameTailLines() {
    }

    /**
     * The lines of a text that holds such a SET, or null when it holds none, or when its statement is too short to be
     * set aside on its line and the parse's own lines already are the account's.
     *
     * @param sql    the text parsed
     * @param spoken its default-channel tokens, end of input included
     * @return the lines, or null
     */
    static List<String> lines(final String sql, final List<Token> spoken) {
        if (sql == null || spoken.size() < 4) {
            return null;
        }
        int start = 0;
        for (int i = 0; i < spoken.size() - 1; i++) {
            final int type = spoken.get(i).getType();
            if (type == FrostlakeLexer.BEGIN || type == FrostlakeLexer.DECLARE) {
                return null;
            }
            if (i == start && type == FrostlakeLexer.SET && i + 3 == spoken.size() - 1
                    && spoken.get(i + 1).getType() == FrostlakeLexer.LPAREN
                    && spoken.get(i + 2).getType() == FrostlakeLexer.RPAREN && i == 0) {
                // A list of no names: its ')' stands where a name is due, and its '=' where the input ends.
                final List<String> lines = new ArrayList<>();
                lines.add(SyntaxErrorListener.sentence(spoken.get(i + 2)));
                lines.add(SyntaxErrorListener.sentence(spoken.get(i + 3)));
                return lines;
            }
            if (i == start && type == FrostlakeLexer.SET && isName(spoken.get(i + 1).getType())
                    && !followsAName(spoken.get(i + 2).getType())) {
                return linesFor(sql, spoken, i);
            }
            if (type == FrostlakeLexer.SEMI) {
                start = i + 1;
            }
        }
        return null;
    }

    /** Whether a token after a SET's name leaves the statement to its other readings. */
    private static boolean followsAName(final int type) {
        return type == FrostlakeLexer.EQ || type == FrostlakeLexer.EQ_EQ || type == FrostlakeLexer.DOT;
    }

    private static List<String> linesFor(final String sql, final List<Token> spoken, final int set) {
        final Token refused = spoken.get(set + 2);
        int end = set + 2;
        while (spoken.get(end).getType() != FrostlakeLexer.SEMI && spoken.get(end).getType() != Token.EOF) {
            end++;
        }
        final int from = spoken.get(set).getStartIndex();
        final int to = spoken.get(end).getType() == Token.EOF ? sql.length() - 1 : spoken.get(end).getStartIndex() - 1;
        return linesSettingAside(sql, refused, from, to);
    }

    /**
     * The lines of a text whose statement at {@code from}..{@code to} is refused at one token alone: that token, and
     * the lines the other statements give with a statement no parse refuses in its place. Null where the statement
     * cannot be set aside on its line.
     *
     * @param sql     the text
     * @param refused the token refused
     * @param from    the statement's first character
     * @param to      the last character before its end
     * @return the lines, or null
     */
    static List<String> linesSettingAside(final String sql, final Token refused, final int from, final int to) {
        if (to - from + 1 < FILLER.length() || sql.substring(from, from + FILLER.length()).indexOf('\n') >= 0
                || sql.substring(from, from + FILLER.length()).indexOf('\r') >= 0) {
            return null;
        }
        // The statement set aside, the lines of the others are those of the text with a statement no parse refuses in
        // its place.
        final char[] text = sql.toCharArray();
        for (int c = from; c <= to && c < text.length; c++) {
            if (text[c] != '\n' && text[c] != '\r') {
                text[c] = ' ';
            }
        }
        for (int c = 0; c < FILLER.length(); c++) {
            text[from + c] = FILLER.charAt(c);
        }
        final List<String> others = SyntaxErrorListener.linesReportedAfresh(new String(text));
        final int[] refusedAt = SyntaxErrorListener.sentenceCoordinates(SyntaxErrorListener.sentence(refused));
        final List<String> lines = new ArrayList<>();
        for (final String line : others) {
            if (before(SyntaxErrorListener.sentenceCoordinates(line), refusedAt)) {
                lines.add(line);
            }
        }
        lines.add(SyntaxErrorListener.sentence(refused));
        for (final String line : others) {
            if (before(refusedAt, SyntaxErrorListener.sentenceCoordinates(line))) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** Whether a place stands before another in the text. */
    private static boolean before(final int[] place, final int[] other) {
        return place != null && other != null
            && (place[0] < other[0] || place[0] == other[0] && place[1] < other[1]);
    }

    private static boolean isName(final int type) {
        return WORDS.contains(type) || type == FrostlakeLexer.QUOTED_IDENTIFIER;
    }
}
