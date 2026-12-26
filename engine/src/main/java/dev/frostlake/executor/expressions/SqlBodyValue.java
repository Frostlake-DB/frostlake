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

import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What a value of a SQL function's body can be: a text, a boolean, or an exact number of so many digits before and
 * after its point.
 *
 * <p>A body whose every value is told so answers alike whether its parameters are read as columns of a row or written
 * out as constants: exact sums, differences and products that stay within a number's 38 digits, comparisons of two
 * numbers or two texts, logic, conditionals, and functions of a text. What the account computes of a constant and of
 * a column by different rules - a division, a FLOAT, a conversion, a date's unit, a value too large - is told nothing
 * of, and such a body has its arguments written out (see {@link SqlBodyTemplate}).
 */
final class SqlBodyValue {

    /** The most digits before the point an argument may hold to be read as a column. */
    static final int ARGUMENT_DIGITS = 18;

    /** The most digits after the point: a product's scale stays its factors' sum up to so many. */
    static final int LARGEST_SCALE = 12;

    /** The most digits a value may need: every sum and every product within them is exact. */
    private static final int MOST_DIGITS = 36;

    static final SqlBodyValue TEXT = new SqlBodyValue('T', 0, 0);

    static final SqlBodyValue BOOLEAN = new SqlBodyValue('B', 0, 0);

    /** The functions that make a text of one. */
    private static final Set<String> TEXT_OF_TEXT = Set.of("UPPER", "LOWER", "TRIM", "LTRIM", "RTRIM");

    private static final Set<String> LENGTHS = Set.of("LENGTH", "LEN");

    private static final Set<String> TESTS = Set.of("STARTSWITH", "ENDSWITH", "CONTAINS");

    private static final Set<String> FIRST_NOT_NULL = Set.of("COALESCE", "NVL", "IFNULL");

    private final char family;

    private final int whole;

    private final int scale;

    private SqlBodyValue(final char family, final int whole, final int scale) {
        this.family = family;
        this.whole = whole;
        this.scale = scale;
    }

    /** An exact number of so many digits, or null for more than is told of. */
    static SqlBodyValue number(final int whole, final int scale) {
        return whole + scale > MOST_DIGITS || scale > LARGEST_SCALE ? null : new SqlBodyValue('N', whole, scale);
    }

    private boolean isNumber() {
        return family == 'N';
    }

    /**
     * What a body answers.
     *
     * @param expr       the body, or a part of it
     * @param names      the parameters' names
     * @param parameters what each parameter's argument is
     * @return what its value can be, or null for a body that has its arguments written out
     */
    static SqlBodyValue of(final Expression expr, final List<String> names, final List<SqlBodyValue> parameters) {
        if (expr == null) {
            return null;
        }
        if (expr.getClass() == LiteralExpression.class) {
            return literal((LiteralExpression) expr);
        }
        if (expr.getClass() == ColumnReferenceExpression.class) {
            final ColumnReferenceExpression reference = (ColumnReferenceExpression) expr;
            final int which = reference.isQualified() || reference.getPositionalOrdinal() != 0
                || reference.getStarArgument() != null ? -1 : names.indexOf(reference.getColumnName());
            return which < 0 ? null : parameters.get(which);
        }
        if (expr.getClass() == UnaryOperationExpression.class) {
            final UnaryOperationExpression unary = (UnaryOperationExpression) expr;
            final SqlBodyValue operand = of(unary.getOperand(), names, parameters);
            final boolean kept = operand != null && (unary.getOperator() == UnaryOperator.NEGATE && operand.isNumber()
                || unary.getOperator() == UnaryOperator.NOT && operand == BOOLEAN);
            return kept ? operand : null;
        }
        if (expr.getClass() == IsNullExpression.class) {
            return of(((IsNullExpression) expr).getOperand(), names, parameters) == null ? null : BOOLEAN;
        }
        if (expr.getClass() == BinaryOperationExpression.class) {
            final BinaryOperationExpression operation = (BinaryOperationExpression) expr;
            return operation.getEscape() != null ? null : operation(operation.getOperator(),
                of(operation.getLeft(), names, parameters), of(operation.getRight(), names, parameters));
        }
        if (expr.getClass() == CaseExpression.class) {
            return conditional((CaseExpression) expr, names, parameters);
        }
        return expr.getClass() == FunctionCallExpression.class
            ? call((FunctionCallExpression) expr, names, parameters) : null;
    }

    private static SqlBodyValue literal(final LiteralExpression literal) {
        final Object value = literal.getValue();
        if (value instanceof Long) {
            return number(BigDecimal.valueOf(((Long) value).longValue()).precision(), 0);
        }
        if (value instanceof BigDecimal) {
            final BigDecimal exact = (BigDecimal) value;
            return exact.scale() < 0 ? null
                : number(Math.max(0, exact.precision() - exact.scale()), exact.scale());
        }
        return value instanceof String ? TEXT : value instanceof Boolean ? BOOLEAN : null;
    }

    private static SqlBodyValue operation(final BinaryOperator operator, final SqlBodyValue left,
                                          final SqlBodyValue right) {
        if (left == null || right == null || left.family != right.family) {
            return null;
        }
        switch (operator) {
            case ADD:
            case SUBTRACT:
                return left.isNumber()
                    ? number(Math.max(left.whole, right.whole) + 1, Math.max(left.scale, right.scale)) : null;
            case MULTIPLY:
                return left.isNumber() ? number(left.whole + right.whole, left.scale + right.scale) : null;
            case EQUAL:
            case NOT_EQUAL:
            case LESS_THAN:
            case LESS_THAN_OR_EQUAL:
            case GREATER_THAN:
            case GREATER_THAN_OR_EQUAL:
                return left == BOOLEAN ? null : BOOLEAN;
            case AND:
            case OR:
                return left == BOOLEAN ? BOOLEAN : null;
            case CONCAT:
                return left == TEXT ? TEXT : null;
            default:
                return null;
        }
    }

    /** A CASE whose branches are of one family; a branch answers at the widest branch's scale. */
    private static SqlBodyValue conditional(final CaseExpression conditional, final List<String> names,
                                            final List<SqlBodyValue> parameters) {
        SqlBodyValue answer = null;
        for (final WhenClause when : conditional.getWhenClauses()) {
            if (when.isOperandMatch() || of(when.getCondition(), names, parameters) != BOOLEAN) {
                return null;
            }
            final SqlBodyValue result = of(when.getResult(), names, parameters);
            answer = answer == null ? result : either(answer, result);
            if (answer == null) {
                return null;
            }
        }
        return conditional.getElseExpression() == null ? answer
            : either(answer, of(conditional.getElseExpression(), names, parameters));
    }

    private static SqlBodyValue either(final SqlBodyValue one, final SqlBodyValue other) {
        if (one == null || other == null || one.family != other.family) {
            return null;
        }
        return one.isNumber() ? number(Math.max(one.whole, other.whole), Math.max(one.scale, other.scale)) : one;
    }

    private static SqlBodyValue call(final FunctionCallExpression call, final List<String> names,
                                     final List<SqlBodyValue> parameters) {
        if (call.getNameExpression() != null || call.getArgumentNames() != null || call.isDistinct() || call.isStar()
                || call.getQuantifier() != null || call.getWithinGroupKeys() != null
                || call.getWithinGroupOrdered() != null || call.getMethodName() != null
                || call.getQualifierDatabase() != null || call.getFunctionName() == null
                || call.getNameParts() != null && call.getNameParts().size() != 1) {
            return null;
        }
        final List<Expression> arguments = call.getArguments();
        final String name = call.getFunctionName().toUpperCase(Locale.ROOT);
        final SqlBodyValue[] given = new SqlBodyValue[arguments.size()];
        for (int i = 0; i < given.length; i++) {
            given[i] = of(arguments.get(i), names, parameters);
            if (given[i] == null) {
                return null;
            }
        }
        if (given.length == 1 && given[0] == TEXT) {
            return TEXT_OF_TEXT.contains(name) ? TEXT : LENGTHS.contains(name) ? number(ARGUMENT_DIGITS, 0) : null;
        }
        if (given.length == 2 && given[0] == TEXT && given[1] == TEXT && TESTS.contains(name)) {
            return BOOLEAN;
        }
        if (given.length == 2 && FIRST_NOT_NULL.contains(name)) {
            return either(given[0], given[1]);
        }
        return given.length == 3 && given[0] == BOOLEAN && "IFF".equals(name) ? either(given[1], given[2]) : null;
    }

    /** Whether a declared or a static type is an exact number of a scale a body may read as a column. */
    static boolean isPlainNumber(final DataType type) {
        return NumericType.isExactNumber(type) && ((NumericType) type).getPrecision() > 0
            && ((NumericType) type).getScale() >= 0 && ((NumericType) type).getScale() <= LARGEST_SCALE;
    }
}
