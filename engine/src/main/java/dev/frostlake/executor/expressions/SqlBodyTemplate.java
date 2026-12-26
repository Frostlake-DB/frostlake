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

package dev.frostlake.executor.expressions;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * The expression of a SQL function's body with its arguments written out, kept with the places its arguments' literals
 * stand at, so that another call whose arguments are written alike takes it over with its own literals.
 *
 * <p>Two calls are written alike when each argument's text is the other's but for the characters of one literal of the
 * same kind and the same length (see {@link ArgumentLiteral}). Their bound texts then hold the same tokens at the same
 * places, and the expression built here is the one a parse of the call's own text builds, positions and all. The nodes
 * that lead to a literal are made anew for each call, since an evaluation keeps what it settles by a node's identity;
 * the others are shared, as are the nodes of a text evaluated again.
 */
final class SqlBodyTemplate {

    private final ArgumentLiteral[] written;

    private final SqlBodyTemplateNode root;

    /** How many nodes are read in several places. */
    private final int shared;

    /** The expression made last: a call with the same arguments again is answered by the very same one. */
    private volatile SqlBodyExpression last;

    private SqlBodyTemplate(final ArgumentLiteral[] written, final SqlBodyTemplateNode root, final int shared) {
        this.written = written;
        this.root = root;
        this.shared = shared;
    }

    /**
     * The template a parsed body gives, or one that says such texts are read each for itself.
     *
     * @param text     the bound text, trimmed
     * @param replaced the replacements made in it (see {@link dev.frostlake.executor.ParameterReferences#bound})
     * @param written  the arguments' texts
     * @param parsed   the expression the text is
     * @return the template
     */
    static SqlBodyTemplate of(final String text, final List<int[]> replaced, final ArgumentLiteral[] written,
                              final Expression parsed) {
        final SqlBodyTemplate unshared = new SqlBodyTemplate(written, null, 0);
        if (!ShapedExpressionParser.isShareable(text)) {
            return unshared;
        }
        final List<SourcePosition> places = new ArrayList<SourcePosition>();
        final List<Integer> parameters = new ArrayList<Integer>();
        int shift = 0;
        for (final int[] one : replaced) {
            final ArgumentLiteral argument = written[one[3]];
            if (argument.isLiteral()) {
                places.add(placeOf(text, one[0] + shift + argument.start()));
                parameters.add(Integer.valueOf(one[3]));
            }
            shift += one[2] - (one[1] - one[0]);
        }
        final Expression[] found = new Expression[places.size()];
        final int[] shared = new int[1];
        final SqlBodyTemplateNode root;
        try {
            root = SqlBodyTemplateNode.leadingTo(parsed, places, parameters, found,
                new IdentityHashMap<Expression, SqlBodyTemplateNode>(), shared);
        } catch (final IllegalStateException readTwice) {
            return unshared;
        }
        for (int i = 0; i < found.length; i++) {
            if (found[i] == null || !isValueOf((LiteralExpression) found[i], written[parameters.get(i).intValue()])) {
                return unshared;
            }
        }
        final SqlBodyTemplate template = new SqlBodyTemplate(written, root, shared[0]);
        template.last = new SqlBodyExpression(written, parsed);
        return template;
    }

    private static boolean isValueOf(final LiteralExpression read, final ArgumentLiteral argument) {
        final LiteralExpression value = argument.value();
        return value != null && value.getType() == read.getType() && value.getValue().equals(read.getValue());
    }

    /** The line and the place in it of a character of a text. */
    private static SourcePosition placeOf(final String text, final int at) {
        int line = 1;
        int lineStart = 0;
        for (int i = 0; i < at; i++) {
            if (text.charAt(i) == '\n') {
                line++;
                lineStart = i + 1;
            }
        }
        return new SourcePosition(line, at - lineStart);
    }

    /**
     * Whether a call's arguments are written as this template's.
     *
     * @param arguments the call's arguments
     * @return whether {@link #expressionOver} answers for them
     */
    boolean isWrittenAs(final ArgumentLiteral[] arguments) {
        for (int i = 0; i < written.length; i++) {
            if (!written[i].isWrittenAs(arguments[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * The body's expression over a call's arguments.
     *
     * @param arguments the call's arguments, written as this template's
     * @return the expression, or null where the bound text is to be read for itself
     */
    Expression expressionOver(final ArgumentLiteral[] arguments) {
        final SqlBodyExpression made = last;
        if (made == null) {
            return null;
        }
        if (root == null || made.isOver(arguments)) {
            return made.expression();
        }
        final LiteralExpression[] values = new LiteralExpression[arguments.length];
        for (int i = 0; i < arguments.length; i++) {
            if (arguments[i].isLiteral()) {
                values[i] = arguments[i].value();
                if (values[i] == null) {
                    return null;
                }
            }
        }
        final Expression expression = root.with(values, new Expression[shared]);
        last = new SqlBodyExpression(arguments, expression);
        return expression;
    }
}
