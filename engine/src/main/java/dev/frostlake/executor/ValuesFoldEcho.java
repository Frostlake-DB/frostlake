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

import dev.frostlake.executor.expressions.BinaryOperationExpression;
import dev.frostlake.executor.expressions.BinaryOperator;
import dev.frostlake.executor.expressions.CallEcho;
import dev.frostlake.executor.expressions.CastExpression;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.ParsedEchoPrinter;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;

import java.util.Locale;

/**
 * How a VALUES item that failed to fold is echoed (see ValuesFoldFault): as a refused item is (see ValuesItemEcho),
 * and with the conversions the plan holds in another form spelled as it holds them (live-verified): a text cast to
 * an exact number is {@code TO_NUMBER}, {@code 'abc'::INT} as {@code TO_NUMBER('abc')} and
 * {@code 'abc'::NUMBER(10,2)} as {@code TO_NUMBER('abc', 10, 2)}; a text's {@code TO_DATE} is a cast,
 * {@code TO_DATE('x')} as {@code CAST('x' AS DATE)}, and its {@code TO_TIMESTAMP} a cast to the default timestamp,
 * {@code CAST('x' AS TIMESTAMP_NTZ(9))}; and {@code TO_VARCHAR} of a value that is no text is a cast to the widest
 * text, {@code CAST(... AS VARCHAR(134217728))}. A text an operation or a call reads as another type is echoed with the
 * conversion: {@code 1 + 'abc'} as {@code 1 + (CAST(TO_NUMBER('abc', 18, 5) AS NUMBER(18,5)))} and
 * {@code DATEADD(day, 1, 'x')} as {@code DATE_ADDDAYSTOTIMESTAMP(1, CAST('x' AS TIMESTAMP_NTZ(9)))}.
 */
final class ValuesFoldEcho implements CallEcho {

    /** The precision of a NUMBER written without one. */
    private static final int DEFAULT_PRECISION = 38;

    private final ValuesItemEcho item;

    private final ExpressionEvaluator typer;

    /** Whether a column the item names is a correlation of the query around a subquery holding the clause. */
    private final boolean correlated;

    ValuesFoldEcho(final ExpressionEvaluator typer) {
        this(typer, false);
    }

    /**
     * @param typer      an evaluator that types the item
     * @param correlated whether a column the item names is a correlation, echoed {@code CORRELATION(FY.ID)}
     */
    ValuesFoldEcho(final ExpressionEvaluator typer, final boolean correlated) {
        this.typer = typer;
        this.item = new ValuesItemEcho(typer);
        this.correlated = correlated;
    }

    @Override
    public String spellConstant(final Expression expression, final ParsedEchoPrinter printer) {
        if (expression instanceof CastExpression && !((CastExpression) expression).isTryMode()) {
            final CastExpression cast = (CastExpression) expression;
            final DataType target = cast.getTargetDataType();
            if (target instanceof NumericType && NumericType.isExactNumber(target) && !NumericType.isDecfloat(target)
                    && typeOf(cast.getExpression()) instanceof StringType) {
                final NumericType number = (NumericType) target;
                final String argument = printer.printed(cast.getExpression());
                if (number.getPrecision() == DEFAULT_PRECISION && number.getScale() == 0) {
                    return "TO_NUMBER(" + argument + ")";
                }
                return "TO_NUMBER(" + argument + ", " + number.getPrecision() + ", " + number.getScale() + ")";
            }
        }
        return item.spellConstant(expression, printer);
    }

    @Override
    public String spellOperand(final BinaryOperationExpression operation, final Expression operand,
                               final ParsedEchoPrinter printer) {
        // A text an exact number is added to is read as a NUMBER(18,5).
        final boolean added = operation.getOperator() == BinaryOperator.ADD
            || operation.getOperator() == BinaryOperator.SUBTRACT;
        if (added && operand instanceof LiteralExpression && typeOf(operand) instanceof StringType
                && isExact(typeOf(operand == operation.getLeft() ? operation.getRight() : operation.getLeft()))) {
            return "(CAST(TO_NUMBER(" + printer.printed(operand) + ", 18, 5) AS NUMBER(18,5)))";
        }
        return item.spellOperand(operation, operand, printer);
    }

    @Override
    public String spellColumn(final ColumnReferenceExpression column, final ParsedEchoPrinter printer) {
        // A column of a relation outside the clause is named with its relation, FY.ID, and a correlation of the query
        // around a subquery holding the clause as one, CORRELATION(FY.ID).
        if (column.isQualified() && column.getPositionalOrdinal() <= 0 && column.getStarArgument() == null
                && column.getColumnName() != null) {
            final String name = SqlIdentifiers.spellAlreadyCanonicalPath(column.getTableName()) + "."
                + SqlIdentifiers.spellCanonical(column.getColumnName());
            return correlated ? "CORRELATION(" + name + ")" : name;
        }
        return item.spellColumn(column, printer);
    }

    @Override
    public String spell(final FunctionCallExpression call, final ParsedEchoPrinter printer) {
        if (call.getFunctionName() != null && call.getArguments().size() == 1
                && (call.getNameParts() == null || call.getNameParts().size() <= 1)) {
            final String name = call.getFunctionName().toUpperCase(Locale.ROOT);
            final Expression argument = call.getArguments().get(0);
            final DataType type = typeOf(argument);
            if (("TO_DATE".equals(name) || "DATE".equals(name)) && type instanceof StringType) {
                return "CAST(" + printer.printed(argument) + " AS DATE)";
            }
            if (("TO_TIMESTAMP".equals(name) || "TO_TIMESTAMP_NTZ".equals(name)) && type instanceof StringType) {
                return "CAST(" + printer.printed(argument) + " AS TIMESTAMP_NTZ(9))";
            }
            if (("TO_VARCHAR".equals(name) || "TO_CHAR".equals(name)) && type != null
                    && !(type instanceof StringType)) {
                return "CAST(" + printer.printed(argument) + " AS VARCHAR(134217728))";
            }
        }
        if ("DATEADD".equalsIgnoreCase(call.getFunctionName()) && call.getArguments().size() == 3
                && typeOf(call.getArguments().get(2)) instanceof StringType
                && "DAY".equalsIgnoreCase(printer.printed(call.getArguments().get(0)))) {
            return "DATE_ADDDAYSTOTIMESTAMP(" + printer.printed(call.getArguments().get(1)) + ", CAST("
                + printer.printed(call.getArguments().get(2)) + " AS TIMESTAMP_NTZ(9)))";
        }
        return item.spell(call, printer);
    }

    private static boolean isExact(final DataType type) {
        return type instanceof NumericType && NumericType.isExactNumber(type) && !NumericType.isDecfloat(type);
    }

    private DataType typeOf(final Expression expression) {
        try {
            return typer.inferStaticType(expression);
        } catch (final RuntimeException untyped) {
            return null;
        }
    }
}
