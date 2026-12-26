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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lexer's tokens keep their text once read: the same string each time, as the source spells it. */
public class TextKeepingTokenTest {

    @Test
    public void aTokenReadsItsTextOnce() {
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of("SELECT \"Col\" FROM t"));
        final List<String> texts = new ArrayList<String>();
        for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
            if (token.getChannel() != Token.DEFAULT_CHANNEL) {
                continue;
            }
            assertTrue(token instanceof TextKeepingToken, token.getClass().getName());
            assertSame(token.getText(), token.getText());
            texts.add(token.getText());
        }
        assertEquals(List.of("SELECT", "\"Col\"", "FROM", "t"), texts);
    }

    @Test
    public void aTextSetIsTheTextRead() {
        final TextKeepingToken token = new TextKeepingToken(Token.EOF, "<EOF>");
        assertEquals("<EOF>", token.getText());
        token.setText("x");
        assertEquals("x", token.getText());
    }
}
