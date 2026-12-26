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

import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * Where a task's COMMENT written without its {@code =} is refused. A task's properties may follow one another with
 * no comma, and a COMMENT that follows a property so is no property to the account unless its {@code =} follows: the
 * statement is refused at the COMMENT itself, where a COMMENT that opens the list or follows a comma is refused at
 * the token after it (live-verified).
 */
final class TaskCommentPlace {

    private TaskCommentPlace() {
    }

    /**
     * The COMMENT a refusal belongs at.
     *
     * @param recognizer the parser that refused
     * @param reported   the token the refusal names so far
     * @return the COMMENT before {@code reported} that follows a task's property with no comma, or null
     */
    static Token refusedAt(final Recognizer<?, ?> recognizer, final Token reported) {
        if (!(recognizer instanceof Parser) || reported == null || reported.getType() == FrostlakeLexer.EQ
                || reported.getTokenIndex() < 2) {
            return null;
        }
        final Parser parser = (Parser) recognizer;
        final TokenStream tokens = parser.getInputStream();
        final Token comment = previous(tokens, reported.getTokenIndex());
        if (comment == null || comment.getType() != FrostlakeLexer.COMMENT) {
            return null;
        }
        final Token before = previous(tokens, comment.getTokenIndex());
        if (before == null) {
            return null;
        }
        // A CREATE's warehouse, read before the statement's tree holds it.
        final Token equals = previous(tokens, before.getTokenIndex());
        final Token name = equals == null ? null : previous(tokens, equals.getTokenIndex());
        if (equals != null && equals.getType() == FrostlakeLexer.EQ && name != null
                && name.getType() == FrostlakeLexer.WAREHOUSE && opensATask(tokens, name.getTokenIndex())) {
            return comment;
        }
        ParserRuleContext root = parser.getContext();
        while (root != null && root.getParent() != null) {
            root = root.getParent();
        }
        return root != null && endsAProperty(root, before.getTokenIndex()) ? comment : null;
    }

    /** Whether the statement a token of an index stands in creates a task. */
    private static boolean opensATask(final TokenStream tokens, final int index) {
        boolean task = false;
        for (Token token = previous(tokens, index); token != null && token.getType() != FrostlakeLexer.SEMI;
                token = previous(tokens, token.getTokenIndex())) {
            if (token.getType() == FrostlakeLexer.TASK) {
                task = true;
            } else if (token.getType() == FrostlakeLexer.CREATE) {
                return task;
            } else if (token.getType() != FrostlakeLexer.OR && token.getType() != FrostlakeLexer.REPLACE
                    && token.getType() != FrostlakeLexer.ALTER) {
                task = false;
            }
        }
        return false;
    }

    /** The token on the default channel before the one at an index, or null. */
    private static Token previous(final TokenStream tokens, final int index) {
        for (int i = index - 1; i >= 0; i--) {
            final Token token = tokens.get(i);
            if (token.getChannel() == Token.DEFAULT_CHANNEL) {
                return token;
            }
        }
        return null;
    }

    /** Whether a task's property read so far ends at the token of an index. */
    private static boolean endsAProperty(final ParseTree tree, final int index) {
        if (!(tree instanceof ParserRuleContext)) {
            return false;
        }
        final ParserRuleContext context = (ParserRuleContext) tree;
        if (context.getStart() == null || context.getStart().getTokenIndex() > index) {
            return false;
        }
        final boolean property = context instanceof FrostlakeParser.TaskOptionContext
            || context instanceof FrostlakeParser.WarehouseClauseContext
                && !(context.getParent() instanceof FrostlakeParser.AlertPropertyContext);
        if (property && context.getStop() != null && context.getStop().getTokenIndex() == index
                && context.exception == null) {
            return true;
        }
        for (int i = 0; i < context.getChildCount(); i++) {
            if (endsAProperty(context.getChild(i), index)) {
                return true;
            }
        }
        return false;
    }
}
