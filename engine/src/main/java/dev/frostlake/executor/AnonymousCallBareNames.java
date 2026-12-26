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
package dev.frostlake.executor;

import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;

/**
 * A name written bare in the arguments of a CALL of a procedure the CALL defines for itself, where a block's value is
 * such a CALL. The account compiles the CALL as a query of its own, with no relation to read, so a bare name there is
 * no block variable but an identifier nothing resolves - a variable is passed as {@code :y} (all live-verified, a
 * block declaring {@code y}):
 * <pre>
 *   RETURN (WITH p AS PROCEDURE … CALL p(y))           EXPRESSION_ERROR at the value: invalid identifier 'Y', its
 *                                                      place counted in SELECT &lt;value&gt;
 *   x := (…), LET x INT := (…)                         the same, its place counted after the assignment's lead-in
 *   LET x := (…), DECLARE x := (…)                     refused as the block compiles, at the name's place in the block
 * </pre>
 * Every bare name refuses so, a column's spelling {@code t.a} as 'T.A' and a quoted {@code "y"} as '"y"'; a name inside
 * a subquery of an argument is that query's own.
 */
public final class AnonymousCallBareNames {

    /** The lead-in of a value the account compiles as a query, {@code SELECT }. */
    public static final int QUERY_LEAD = 7;

    /** The lead-in of a value given to a variable, the query's and the assignment's. */
    public static final int ASSIGNED_LEAD = 15;

    private AnonymousCallBareNames() {
    }

    /**
     * The first name written bare in a CALL's arguments, in the order written, or null.
     *
     * @param arguments the arguments, or null
     * @return the name, or null
     */
    public static FrostlakeParser.QualifiedNameContext firstIn(final ParseTree arguments) {
        if (arguments == null || arguments instanceof FrostlakeParser.SelectStatementContext) {
            return null;
        }
        if (arguments instanceof FrostlakeParser.QualifiedNameExprContext) {
            return ((FrostlakeParser.QualifiedNameExprContext) arguments).qualifiedName();
        }
        for (int i = 0; i < arguments.getChildCount(); i++) {
            final FrostlakeParser.QualifiedNameContext found = firstIn(arguments.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * The first name written bare in the arguments of a CALL of its own procedure that an expression holds, outside
     * its subqueries, or null.
     *
     * @param expression the expression
     * @return the name, or null
     */
    public static FrostlakeParser.QualifiedNameContext firstInCallsOf(final ParseTree expression) {
        if (expression == null || expression instanceof FrostlakeParser.SelectStatementContext) {
            return null;
        }
        if (expression instanceof FrostlakeParser.AnonymousCallExprContext) {
            return firstIn(((FrostlakeParser.AnonymousCallExprContext) expression).callArguments());
        }
        for (int i = 0; i < expression.getChildCount(); i++) {
            final FrostlakeParser.QualifiedNameContext found = firstInCallsOf(expression.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * The refusal of a bare name, its place counted in the query the value compiles as: on the value's first line
     * from the value's start after {@code lead} columns, on a later line as the line has it.
     *
     * @param name  the name
     * @param value the first token of the value
     * @param lead  the columns the query counts before the value
     * @return the refusal's message
     */
    public static String refusalIn(final FrostlakeParser.QualifiedNameContext name, final Token value,
                                   final int lead) {
        final Token at = name.getStart();
        final int line = at.getLine() - value.getLine() + 1;
        final int position = line == 1 ? at.getCharPositionInLine() - value.getCharPositionInLine() + lead
            : at.getCharPositionInLine();
        return SqlCompilationError.at(line, position, detail(name));
    }

    /**
     * The refusal of a bare name at its own place.
     *
     * @param name the name
     * @return the refusal's message
     */
    public static String refusalAt(final FrostlakeParser.QualifiedNameContext name) {
        return SqlCompilationError.at(name.getStart().getLine(), name.getStart().getCharPositionInLine(),
            detail(name));
    }

    /** {@code invalid identifier '<name>'}, each part spelled as a refusal echoes it. */
    private static String detail(final FrostlakeParser.QualifiedNameContext name) {
        final StringBuilder spelled = new StringBuilder();
        for (int i = 0; i < name.getChildCount(); i++) {
            final ParseTree part = name.getChild(i);
            if (part instanceof ParserRuleContext) {
                spelled.append(spelled.length() == 0 ? "" : ".")
                    .append(SqlIdentifiers.spellAsWritten(part.getText()));
            }
        }
        return "invalid identifier '" + spelled + "'";
    }
}
