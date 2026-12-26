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

import org.antlr.v4.runtime.BufferedTokenStream;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;

import java.util.ArrayList;
import java.util.List;

/**
 * A MERGE refused after its source's alias, before its ON, reads on from the ON as if the alias part were not written:
 * a time travel clause after the alias is refused at its AT, one after a bare VALUES list, read as the alias and its
 * column list, at the '=>', and a fault the rest of the statement holds is the next line (all live-verified):
 *
 * <pre>
 *   USING src s AT(OFFSET => -1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7     'AT'
 *   USING VALUES (1) AT(OFFSET => -1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7 '=>'
 *   USING src s (x) zz ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = = 7             'zz', then the second '='
 *   USING src AS s, t ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = = 7              ',' alone
 * </pre>
 */
final class MergeSourceAliasLines {

    private MergeSourceAliasLines() {
    }

    /**
     * The lines for a fault the parse meets in a MERGE's alias part, or null for any other fault: the refused token,
     * then what the text reports with the alias part blanked where it stands, every line break kept. A comma, or a
     * fault without an ON after the alias part, is the refused token alone.
     *
     * @param parser the parser
     * @param fault  the recognition error, or null
     * @param named  the token the line names
     * @param sql    the text parsed
     * @return the lines, or null
     */
    static List<String> lines(final Parser parser, final RecognitionException fault, final Token named,
                              final String sql) {
        ParserRuleContext context = fault != null && fault.getCtx() instanceof ParserRuleContext
            ? (ParserRuleContext) fault.getCtx() : parser.getContext();
        if (context instanceof FrostlakeParser.IdentifierContext) {
            context = context.getParent();
        }
        if (context instanceof FrostlakeParser.IdentifierListContext) {
            context = context.getParent();
        }
        if (!(context instanceof FrostlakeParser.MergeStatementContext)) {
            return null;
        }
        final FrostlakeParser.MergeStatementContext merge = (FrostlakeParser.MergeStatementContext) context;
        if (merge.mergeSource() == null || merge.mergeSource().getStop() == null || merge.ON() != null
                || named.getType() == FrostlakeLexer.ON) {
            return null;
        }
        final int sourceEnd = merge.mergeSource().getStop().getTokenIndex();
        boolean aliased = false;
        for (final FrostlakeParser.IdentifierContext alias : merge.identifier()) {
            aliased |= alias.getStart().getTokenIndex() > sourceEnd;
        }
        if (!aliased || named.getTokenIndex() <= sourceEnd) {
            return null;
        }
        final List<String> lines = new ArrayList<>();
        lines.add(SyntaxErrorListener.sentence(named));
        final TokenStream tokens = parser.getInputStream();
        if (tokens instanceof BufferedTokenStream) {
            ((BufferedTokenStream) tokens).fill();
        }
        int depth = 0;
        Token on = null;
        Token first = null;
        for (int i = sourceEnd + 1; i < tokens.size() && on == null; i++) {
            final Token token = tokens.get(i);
            if (token.getChannel() != Token.DEFAULT_CHANNEL) {
                continue;
            }
            if (token.getType() == Token.EOF || token.getType() == FrostlakeLexer.SEMI) {
                break;
            }
            if (first == null) {
                first = token;
            }
            if (token.getType() == FrostlakeLexer.LPAREN) {
                depth++;
            } else if (token.getType() == FrostlakeLexer.RPAREN) {
                depth--;
            } else if (token.getType() == FrostlakeLexer.ON && depth == 0) {
                on = token;
            }
        }
        // A comma after the alias is the statement's one line: USING src AS s, t ON … names the comma alone.
        if (named.getType() == FrostlakeLexer.COMMA || on == null || first == null || sql == null || on.getStartIndex() > sql.length()) {
            return lines;
        }
        final char[] text = sql.toCharArray();
        for (int c = first.getStartIndex(); c < on.getStartIndex(); c++) {
            if (text[c] != '\n' && text[c] != '\r') {
                text[c] = ' ';
            }
        }
        lines.addAll(SyntaxErrorListener.linesReportedAfresh(new String(text)));
        return lines;
    }
}
