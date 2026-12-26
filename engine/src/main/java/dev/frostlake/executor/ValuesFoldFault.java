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

import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.expressions.BinaryOperationExpression;
import dev.frostlake.executor.expressions.BinaryOperator;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.ParsedEchoPrinter;
import dev.frostlake.executor.expressions.SubqueryExpression;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;

import org.antlr.v4.runtime.tree.ParseTree;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * A VALUES item is folded to its constant while the statement compiles, so a data exception raised computing it is
 * no row's fault but the item's refusal: {@code INSERT INTO t (f) VALUES (1e308::NUMBER(38,0))} and
 * {@code SELECT $1 FROM VALUES ('abc'::INT)} are {@code Invalid expression [...] in VALUES clause} (2014 / 22000),
 * not {@code Number out of representable range} or {@code Numeric value 'abc' is not recognized}. A value that
 * computes but does not fit its target column is still the row's DML failure, and an item that reads a query is
 * computed as the statement runs, unless the query is one constant item of no source.
 */
final class ValuesFoldFault {

    /** The SQLSTATE class of a data exception. */
    private static final String DATA_EXCEPTION_CLASS = "22";

    /** The integer digits a NUMBER holds at most. */
    private static final int MAX_DIGITS = 38;

    private ValuesFoldFault() {
    }

    /**
     * The failure a VALUES item raised while it was computed, as the statement reports it.
     *
     * @param failure  what computing the item raised
     * @param written  the item as the statement holds it
     * @param item     the item, parsed, or null when it is no expression
     * @param typer    an evaluator that types the item, for its echo
     * @param executor the executor that reads the item's query, or null
     * @return the item's refusal for a data exception, else {@code failure} itself
     */
    static RuntimeException refusalOf(final RuntimeException failure, final ParseTree written, final Expression item,
                                      final ExpressionEvaluator typer, final QueryExecutor executor) {
        if (item == null) {
            return failure;
        }
        // An item that is a query of one constant item and no source is that item: (SELECT 'abc'::INT) folds, and
        // is refused, as 'abc'::INT is.
        Expression folded = item;
        if (holdsQuery(written)) {
            final Expression constant = item instanceof SubqueryExpression && executor != null
                ? ConstantSubqueries.soleConstantItem(executor, (SubqueryExpression) item) : null;
            if (constant == null) {
                return failure;
            }
            folded = constant;
        }
        if (!isDataException(failure)) {
            return failure;
        }
        final RuntimeException refusal = refusalEchoing(folded, typer);
        return refusal != null ? refusal : failure;
    }

    /**
     * Whether a data exception computing a VALUES item is folded away: an arithmetic operation or a concatenation over
     * a NULL operand folds to NULL before its other operand is computed, so {@code VALUES (NULL + 'abc'::INT)} and
     * {@code VALUES (NULL || 'abc'::INT)} hold NULL.
     *
     * @param failure  what computing the item raised
     * @param item     the item, parsed, or null when it is no expression
     * @param typer    an evaluator that types the item
     * @param executor the executor that reads the item's queries, or null
     * @return whether the item's value is NULL
     */
    static boolean foldsToNull(final RuntimeException failure, final Expression item, final ExpressionEvaluator typer,
                               final QueryExecutor executor) {
        return item != null && isDataException(failure) && foldsAway(item, typer, executor);
    }

    /** Whether an item folds to NULL: as ValuesFoldRule folds it, or as a concatenation of such an operand. */
    private static boolean foldsAway(final Expression item, final ExpressionEvaluator typer,
                                     final QueryExecutor executor) {
        if (item instanceof BinaryOperationExpression
                && ((BinaryOperationExpression) item).getOperator() == BinaryOperator.CONCAT) {
            final BinaryOperationExpression concatenation = (BinaryOperationExpression) item;
            return foldsAway(concatenation.getLeft(), typer, executor)
                || foldsAway(concatenation.getRight(), typer, executor);
        }
        return ValuesFoldRule.foldsToNull(item, typer, executor);
    }

    /**
     * The refusal of a VALUES item whose computed value is an exact number of more integer digits than any NUMBER
     * holds: {@code VALUES (99999999999999999999999999999999999999 + 1)} does not fold, and is
     * {@code Invalid expression [99999999999999999999999999999999999999 + 1] in VALUES clause}.
     *
     * @param value the item's computed value
     * @param item  the item, parsed, or null when it is no expression
     * @param typer an evaluator that types the item
     * @return the refusal to throw, or null when the value folds
     */
    static RuntimeException overflowOf(final Object value, final Expression item, final ExpressionEvaluator typer) {
        if (item == null || !(value instanceof BigDecimal || value instanceof BigInteger)) {
            return null;
        }
        final BigDecimal number = value instanceof BigDecimal ? (BigDecimal) value : new BigDecimal((BigInteger) value);
        if (number.signum() == 0 || number.precision() - number.scale() <= MAX_DIGITS) {
            return null;
        }
        final DataType type;
        try {
            type = typer.inferStaticType(item);
        } catch (final RuntimeException untyped) {
            return null;
        }
        if (!(type instanceof NumericType) || !NumericType.isExactNumber(type) || NumericType.isDecfloat(type)) {
            return null;
        }
        return refusalEchoing(item, typer);
    }

    /** Whether a failure is a data exception, not a compilation error. */
    private static boolean isDataException(final RuntimeException failure) {
        if (FailureCode.messageOf(failure).startsWith(SqlCompilationError.PREFIX)) {
            return false;
        }
        final FailureCode code = FailureCode.ofClient(failure);
        return code != null && code.state() != null && code.state().startsWith(DATA_EXCEPTION_CLASS);
    }

    /**
     * The refusal of a VALUES item that is no constant, echoed as the plan holds it.
     *
     * @param item  the item, parsed
     * @param typer an evaluator that types the item, for its echo
     * @return the refusal, or null when the item cannot be echoed
     */
    static RuntimeException refusalEchoing(final Expression item, final ExpressionEvaluator typer) {
        return refusalEchoing(item, typer, false);
    }

    /**
     * The refusal of a VALUES item that reads a name from outside the clause, echoed as the plan holds it.
     *
     * @param item       the item, parsed
     * @param typer      an evaluator that types the item, for its echo
     * @param correlated whether the name is a correlation of the query around a subquery holding the clause
     * @return the refusal, or null when the item cannot be echoed
     */
    static RuntimeException refusalEchoing(final Expression item, final ExpressionEvaluator typer,
                                           final boolean correlated) {
        String echo;
        try {
            echo = ParsedEchoPrinter.print(item, new ValuesFoldEcho(typer, correlated));
        } catch (final RuntimeException unprintable) {
            echo = null;
        }
        if (echo == null) {
            return null;
        }
        return new RuntimeException(SqlCompilationError.of("Invalid expression [" + echo + "] in VALUES clause"));
    }

    /** Whether the item reads a query anywhere in it. */
    private static boolean holdsQuery(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (holdsQuery(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }
}
