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

import dev.frostlake.executor.expressions.ArrayAccessExpression;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.ObjectAccessExpression;
import dev.frostlake.executor.expressions.SourcePosition;
import dev.frostlake.functions.table.Flatten;
import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.ParserRuleContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A lateral item that calls FLATTEN on the row to its left in the plainest way: its INPUT is a column of that
 * row or a path into one, and what else it writes is a literal. For such a call everything but the INPUT's value
 * belongs to the statement - the function, the parameter each argument fills, the columns answered - so the item
 * is planned as any lateral item is for the first row it is called for, and for the rows after it only the INPUT
 * is read and the function called (see {@link LateralFlattenRun}).
 *
 * <p>Any other call is no such item and is planned for each row as it always was: a FLATTEN whose INPUT calls a
 * function, holds a query or is computed; an argument that is no literal; a call joined with an ON, sampled,
 * pivoted, or written with anything beside its arguments.
 */
final class LateralFlatten {

    /** The parameters the positional form fills, in order. */
    private static final String[] POSITIONAL = {"INPUT", "PATH", "OUTER", "RECURSIVE", "MODE"};

    // The lateral items this thread has planned for a row so far (see referencesPlanned).
    private static final ThreadLocal<long[]> PLANNED = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    private final List<String> parameters = new ArrayList<>();
    private final List<String> texts = new ArrayList<>();
    private final List<SourcePosition> origins = new ArrayList<>();
    private int input = -1;
    private Expression inputExpression;

    private LateralFlatten() {
    }

    /**
     * The call a lateral item writes, when it is one of this kind.
     *
     * @param executor the executor planning the item
     * @param ref      the lateral item
     * @return the call, or null for an item planned for each row
     */
    static LateralFlatten of(final QueryExecutor executor, final FrostlakeParser.TableReferenceContext ref) {
        final FrostlakeParser.TableSourceContext source = ref.tableSource();
        if (source == null || ref.pivotClause() != null || ref.unpivotClause() != null
                || ref.matchRecognizeClause() != null || ref.sampleClause() != null
                || !(executor.getFunctionRegistry().getTableFunction("FLATTEN") instanceof Flatten)) {
            return null;
        }
        final LateralFlatten call = new LateralFlatten();
        boolean plain;
        if (source.FLATTEN() != null && source.flattenArgList() != null) {
            // FLATTEN( … ) written without TABLE; an OVER clause after it leaves the item to the general plan.
            final FrostlakeParser.FlattenArgListContext written = source.flattenArgList();
            plain = source.getChildCount() == 4;
            if (written.namedArgumentList() != null) {
                plain = plain && call.addNamed(executor, written.namedArgumentList().namedArgument());
            } else {
                plain = plain && call.add(executor, POSITIONAL[0], written.expression())
                    && call.addNamed(executor, written.namedArgument());
            }
        } else if (source.TABLE() != null && source.expression() != null && source.getChildCount() == 4) {
            plain = call.addCall(executor, source.expression());
        } else {
            plain = false;
        }
        return plain && call.input >= 0 ? call : null;
    }

    /** The arguments of a call written inside TABLE( … ), when it is FLATTEN's and writes nothing beside them. */
    private boolean addCall(final QueryExecutor executor, final FrostlakeParser.ExpressionContext written) {
        if (written instanceof FrostlakeParser.FunctionCallExprContext) {
            final FrostlakeParser.FunctionCallExprContext byPlace = (FrostlakeParser.FunctionCallExprContext) written;
            if (!namesFlatten(byPlace.functionName()) || byPlace.functionArgList() == null
                    || byPlace.getChildCount() != 4) {
                return false;
            }
            final List<FrostlakeParser.FunctionArgContext> arguments = byPlace.functionArgList().functionArg();
            if (arguments.size() > POSITIONAL.length) {
                return false;
            }
            for (int i = 0; i < arguments.size(); i++) {
                final FrostlakeParser.FunctionArgContext argument = arguments.get(i);
                if (argument.getChildCount() != 1
                        || !(argument.booleanExpr() instanceof FrostlakeParser.ValueExprContext)
                        || !add(executor, POSITIONAL[i],
                            ((FrostlakeParser.ValueExprContext) argument.booleanExpr()).expression())) {
                    return false;
                }
            }
            return true;
        }
        if (written instanceof FrostlakeParser.FunctionCallNamedArgsExprContext) {
            final FrostlakeParser.FunctionCallNamedArgsExprContext byName =
                (FrostlakeParser.FunctionCallNamedArgsExprContext) written;
            return namesFlatten(byName.functionName()) && byName.namedArgumentList() != null
                && byName.getChildCount() == 4 && addNamed(executor, byName.namedArgumentList().namedArgument());
        }
        if (written instanceof FrostlakeParser.FunctionCallMixedArgsExprContext) {
            final FrostlakeParser.FunctionCallMixedArgsExprContext mixed =
                (FrostlakeParser.FunctionCallMixedArgsExprContext) written;
            // The name, the brackets, one positional argument, and each named one behind its comma.
            return namesFlatten(mixed.functionName()) && mixed.expression().size() == 1
                && mixed.getChildCount() == 4 + 2 * mixed.namedArgument().size()
                && add(executor, POSITIONAL[0], mixed.expression(0)) && addNamed(executor, mixed.namedArgument());
        }
        return false;
    }

    private static boolean namesFlatten(final FrostlakeParser.FunctionNameContext name) {
        final String[] parts = ParseTreeText.functionNameParts(name);
        return parts != null && parts.length == 1 && "FLATTEN".equals(parts[0]);
    }

    private boolean addNamed(final QueryExecutor executor, final List<FrostlakeParser.NamedArgumentContext> named) {
        for (final FrostlakeParser.NamedArgumentContext argument : named) {
            if (argument.expression() == null || argument.argumentRow() != null || argument.selectStatement() != null
                    || !add(executor, argument.variableName().getText().toUpperCase(Locale.ROOT),
                        argument.expression())) {
                return false;
            }
        }
        return true;
    }

    /** Adds one argument; false when it is none this kind of call writes. */
    private boolean add(final QueryExecutor executor, final String parameter, final ParserRuleContext written) {
        boolean known = false;
        for (final String taken : POSITIONAL) {
            known = known || taken.equals(parameter);
        }
        if (!known || parameters.contains(parameter)) {
            return false;
        }
        final String text = executor.getOriginalText(written).trim();
        final Expression parsed;
        try {
            parsed = ExpressionEvaluator.parse(text);
        } catch (final RuntimeException unparsed) {
            return false;
        }
        if (POSITIONAL[0].equals(parameter)) {
            if (!readsARowPlainly(parsed)) {
                return false;
            }
            input = parameters.size();
            inputExpression = parsed;
        } else if (parsed == null || parsed.getClass() != LiteralExpression.class) {
            return false;
        }
        parameters.add(parameter);
        texts.add(text);
        origins.add(new SourcePosition(written.getStart().getLine(), written.getStart().getCharPositionInLine()));
        return true;
    }

    /** Whether an expression is a column, or a path or a literal subscript into one. */
    private static boolean readsARowPlainly(final Expression written) {
        Expression read = written;
        while (read != null) {
            if (read.getClass() == ObjectAccessExpression.class) {
                read = ((ObjectAccessExpression) read).getBase();
            } else if (read.getClass() == ArrayAccessExpression.class) {
                final Expression index = ((ArrayAccessExpression) read).getIndex();
                if (index == null || index.getClass() != LiteralExpression.class) {
                    return false;
                }
                read = ((ArrayAccessExpression) read).getArray();
            } else {
                break;
            }
        }
        if (read == null || read.getClass() != ColumnReferenceExpression.class) {
            return false;
        }
        final ColumnReferenceExpression column = (ColumnReferenceExpression) read;
        final String name = column.getColumnName();
        return name != null && column.getPositionalOrdinal() <= 0 && column.getStarArgument() == null
            && !name.startsWith("$") && !"NEXTVAL".equalsIgnoreCase(name) && !"CURRVAL".equalsIgnoreCase(name)
            && (!column.isQualified() || column.getTableName().indexOf('.') < 0);
    }

    /** @return the parameter each argument fills, in the order written */
    List<String> parameters() {
        return parameters;
    }

    /** @return each argument's text */
    List<String> texts() {
        return texts;
    }

    /** @return where each argument is written */
    List<SourcePosition> origins() {
        return origins;
    }

    /** @return the place of the INPUT among the arguments */
    int input() {
        return input;
    }

    /** @return the INPUT, parsed */
    Expression inputExpression() {
        return inputExpression;
    }

    /** Counts one lateral item planned for one row to its left (see {@link #referencesPlanned}). */
    static void notePlanned() {
        PLANNED.get()[0]++;
    }

    /**
     * How many times this thread has planned a lateral item for a row to its left so far: once for each row of
     * an item planned row by row, once for all the rows of a run of a call of this kind. The difference between two
     * readings is the number planned between them.
     *
     * @return the count
     */
    static long referencesPlanned() {
        return PLANNED.get()[0];
    }
}
