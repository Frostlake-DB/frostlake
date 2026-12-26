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

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.TokenFactory;
import org.antlr.v4.runtime.TokenSource;
import org.antlr.v4.runtime.misc.Pair;

/** Makes the lexer's tokens {@link TextKeepingToken}s, as the default factory makes plain ones. */
public final class TextKeepingTokenFactory implements TokenFactory<CommonToken> {

    /** The one factory: it keeps no state. */
    public static final TextKeepingTokenFactory INSTANCE = new TextKeepingTokenFactory();

    private TextKeepingTokenFactory() {
    }

    @Override
    public CommonToken create(final Pair<TokenSource, CharStream> source, final int type, final String text,
                              final int channel, final int start, final int stop, final int line,
                              final int charPositionInLine) {
        final CommonToken token = new TextKeepingToken(source, type, channel, start, stop);
        token.setLine(line);
        token.setCharPositionInLine(charPositionInLine);
        if (text != null) {
            token.setText(text);
        }
        return token;
    }

    @Override
    public CommonToken create(final int type, final String text) {
        return new TextKeepingToken(type, text);
    }
}
