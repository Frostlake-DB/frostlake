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

import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.SqlCharStream;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;

/**
 * A statement's text as the query history lists it: the secret a statement sets is not shown. The account lists
 * five smiling faces between the literal's first and last character - {@code PASSWORD = '☺☺☺☺☺'},
 * {@code SECRET_STRING = $☺☺☺☺☺$} - whatever the literal's length, and leaves an empty one as written.
 *
 * <p>What is masked follows the statement, read by its tokens so that one the parser refuses is masked too. In a
 * CREATE or an ALTER of a secret, a user, a stage or an integration, and in a COPY, the literal a
 * {@code PASSWORD}, {@code SECRET_STRING}, {@code OAUTH_REFRESH_TOKEN}, {@code OAUTH_CLIENT_ID} or
 * {@code OAUTH_CLIENT_SECRET} is set to is masked, and so is every literal inside the parentheses of
 * {@code CREDENTIALS = (…)} and {@code ENCRYPTION = (…)}, the encryption's type included. Nothing else is: a
 * comment, a user name, a query's comparison with a column named PASSWORD and a routine's body are listed as
 * written. A statement EXECUTE IMMEDIATE runs from a literal is masked inside the literal.
 */
public final class SecretLiteralMask {

    private static final String FACES = "☺☺☺☺☺";
    /** How far into a statement the kind of object it creates or alters is looked for. */
    private static final int HEAD = 8;

    private SecretLiteralMask() {
    }

    /**
     * The text as the history lists it.
     *
     * @param text a statement, or several, as written; may be null
     * @return the text with its secrets masked, the same text where it sets none
     */
    public static String of(final String text) {
        if (text == null || !mayHoldSecret(text)) {
            return text;
        }
        final FrostlakeLexer lexer = new FrostlakeLexer(SqlCharStream.of(text));
        lexer.removeErrorListeners();
        final CommonTokenStream stream = new CommonTokenStream(lexer);
        stream.fill();
        final List<Token> tokens = new ArrayList<>();
        for (final Token token : stream.getTokens()) {
            if (token.getChannel() == Token.DEFAULT_CHANNEL && token.getType() != Token.EOF) {
                tokens.add(token);
            }
        }
        final List<Token> masked = new ArrayList<>();
        final List<String> replacements = new ArrayList<>();
        int from = 0;
        for (int i = 0; i <= tokens.size(); i++) {
            if (i == tokens.size() || ";".equals(tokens.get(i).getText())) {
                maskStatement(tokens, from, i, masked, replacements);
                from = i + 1;
            }
        }
        if (masked.isEmpty()) {
            return text;
        }
        final StringBuilder listed = new StringBuilder(text.length());
        int copied = 0;
        for (int i = 0; i < masked.size(); i++) {
            final int start = text.offsetByCodePoints(0, masked.get(i).getStartIndex());
            final int end = text.offsetByCodePoints(0, masked.get(i).getStopIndex() + 1);
            listed.append(text, copied, start).append(replacements.get(i));
            copied = end;
        }
        return listed.append(text, copied, text.length()).toString();
    }

    /** Whether a statement, or one of several, sets a secret the history would mask. */
    public static boolean holdsSecret(final String text) {
        return text != null && !of(text).equals(text);
    }

    /** Whether the text names anything a statement sets a secret by, in any case. */
    private static boolean mayHoldSecret(final String text) {
        final int length = text.length();
        for (int i = 0; i < length; i++) {
            switch (text.charAt(i)) {
                case 'P':
                case 'p':
                    if (text.regionMatches(true, i, "PASSWORD", 0, 8)) {
                        return true;
                    }
                    break;
                case 'S':
                case 's':
                    if (text.regionMatches(true, i, "SECRET_STRING", 0, 13)) {
                        return true;
                    }
                    break;
                case 'O':
                case 'o':
                    if (text.regionMatches(true, i, "OAUTH_", 0, 6)) {
                        return true;
                    }
                    break;
                case 'C':
                case 'c':
                    if (text.regionMatches(true, i, "CREDENTIALS", 0, 11)) {
                        return true;
                    }
                    break;
                case 'E':
                case 'e':
                    if (text.regionMatches(true, i, "ENCRYPTION", 0, 10)) {
                        return true;
                    }
                    break;
                default:
                    break;
            }
        }
        return false;
    }

    /** Collects the literals to mask of the statement that the tokens from {@code from} up to {@code to} are. */
    private static void maskStatement(final List<Token> tokens, final int from, final int to,
                                      final List<Token> masked, final List<String> replacements) {
        if (to - from < 3) {
            return;
        }
        final String first = word(tokens.get(from));
        if ("EXECUTE".equals(first) && "IMMEDIATE".equals(word(tokens.get(from + 1)))
                && isLiteral(tokens.get(from + 2))) {
            final String written = tokens.get(from + 2).getText();
            final String listed = maskRun(written);
            if (!listed.equals(written)) {
                masked.add(tokens.get(from + 2));
                replacements.add(listed);
            }
            return;
        }
        if (!"COPY".equals(first) && !setsAnObjectWithSecrets(tokens, from, to)) {
            return;
        }
        int i = from + 1;
        while (i + 2 < to) {
            final String key = word(tokens.get(i));
            if (!"=".equals(tokens.get(i + 1).getText())) {
                i++;
                continue;
            }
            if (isSecretKey(key) && isLiteral(tokens.get(i + 2))) {
                add(tokens.get(i + 2), masked, replacements);
                i += 3;
            } else if (("CREDENTIALS".equals(key) || "ENCRYPTION".equals(key))
                    && "(".equals(tokens.get(i + 2).getText())) {
                i += 3;
                while (i < to && !")".equals(tokens.get(i).getText())) {
                    if (isLiteral(tokens.get(i))) {
                        add(tokens.get(i), masked, replacements);
                    }
                    i++;
                }
            } else {
                i++;
            }
        }
    }

    /** Whether the statement creates or alters a secret, a user, a stage or an integration. */
    private static boolean setsAnObjectWithSecrets(final List<Token> tokens, final int from, final int to) {
        final String first = word(tokens.get(from));
        if (!"CREATE".equals(first) && !"ALTER".equals(first)) {
            return false;
        }
        for (int i = from + 1; i < to && i < from + HEAD; i++) {
            final String kind = word(tokens.get(i));
            if ("SECRET".equals(kind) || "USER".equals(kind) || "STAGE".equals(kind)
                    || "INTEGRATION".equals(kind)) {
                return true;
            }
            if (isLiteral(tokens.get(i)) || "(".equals(kind) || "=".equals(kind)) {
                return false;
            }
        }
        return false;
    }

    private static boolean isSecretKey(final String key) {
        return "PASSWORD".equals(key) || "SECRET_STRING".equals(key) || "OAUTH_REFRESH_TOKEN".equals(key)
            || "OAUTH_CLIENT_ID".equals(key) || "OAUTH_CLIENT_SECRET".equals(key);
    }

    private static boolean isLiteral(final Token token) {
        return token.getType() == FrostlakeLexer.STRING_LITERAL
            || token.getType() == FrostlakeLexer.DOLLAR_QUOTED_STRING;
    }

    private static String word(final Token token) {
        return token.getText().toUpperCase(Locale.ROOT);
    }

    private static void add(final Token literal, final List<Token> masked, final List<String> replacements) {
        final String written = literal.getText();
        final int quote = literal.getType() == FrostlakeLexer.DOLLAR_QUOTED_STRING ? 2 : 1;
        if (written.length() <= 2 * quote) {
            return;
        }
        masked.add(literal);
        replacements.add(written.charAt(0) + FACES + written.charAt(written.length() - 1));
    }

    /** The literal EXECUTE IMMEDIATE runs, with the statement it holds masked; the literal itself where none is. */
    private static String maskRun(final String written) {
        if (written.startsWith("$$")) {
            final String held = written.substring(2, written.length() - 2);
            final String listed = of(held);
            return listed.equals(held) ? written : "$$" + listed + "$$";
        }
        final String held = SqlStringLiterals.decode(written);
        final String listed = of(held);
        return listed.equals(held) ? written : SqlStringLiterals.encode(listed);
    }
}
