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
import org.antlr.v4.runtime.TokenSource;
import org.antlr.v4.runtime.misc.Pair;

/**
 * A token that keeps its text once read. A plain token reads it from the source text on every call, a new string each
 * time, while the checks a statement passes read the tokens of a cached procedure body or view on every run.
 */
public final class TextKeepingToken extends CommonToken {

    private static final long serialVersionUID = 1L;

    /**
     * @param source  the lexer and the text it reads
     * @param type    the token type
     * @param channel the channel
     * @param start   its first character's index
     * @param stop    its last character's index
     */
    public TextKeepingToken(final Pair<TokenSource, CharStream> source, final int type, final int channel,
                            final int start, final int stop) {
        super(source, type, channel, start, stop);
    }

    /**
     * @param type the token type
     * @param text its text
     */
    public TextKeepingToken(final int type, final String text) {
        super(type, text);
    }

    @Override
    public String getText() {
        if (text == null) {
            // Read once; a token's text never changes but where it is set, which sets this field too.
            text = super.getText();
        }
        return text;
    }
}
