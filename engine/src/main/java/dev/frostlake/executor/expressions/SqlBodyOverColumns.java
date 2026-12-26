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

import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.metastore.model.Parameter;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.BooleanType;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;
import dev.frostlake.types.UuidType;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * A SQL function's body read over its arguments as over the columns of a row, for the calls one place makes whose
 * arguments are of the same types: the expression is one and the same for every call, so what an evaluation settles of
 * its nodes stands for the next. Only a body that answers so what it answers with its arguments written out is read
 * this way (see {@link SqlBodyValue}); a call it cannot take is answered by the body with its arguments written out.
 */
final class SqlBodyOverColumns {

    /** What {@link #answer} hands back for a call that is not read this way. */
    static final Object NOT_TAKEN = new Object();

    /** Each parameter's type as the body reads its argument (see {@link dev.frostlake.executor.SqlArgumentText}). */
    private final List<DataType> types;

    private final Expression body;

    private final ExpressionEvaluator evaluator;

    private SqlBodyOverColumns(final List<DataType> types, final Expression body,
                               final ExpressionEvaluator evaluator) {
        this.types = types;
        this.body = body;
        this.evaluator = evaluator;
    }

    /**
     * The body over arguments of some types.
     *
     * @param plan          the body's plan
     * @param types         each parameter's type as the body reads its argument
     * @param functions     the functions
     * @param queryExecutor runs the statement
     * @return the body, or null where it is read with its arguments written out
     */
    static SqlBodyOverColumns of(final SqlBodyPlan plan, final List<DataType> types, final FunctionRegistry functions,
                                 final QueryExecutor queryExecutor) {
        final List<SqlBodyValue> values = new ArrayList<SqlBodyValue>();
        final List<TableColumn> columns = new ArrayList<TableColumn>();
        for (int i = 0; i < types.size(); i++) {
            final DataType type = types.get(i);
            values.add(type instanceof NumericType
                ? SqlBodyValue.number(SqlBodyValue.ARGUMENT_DIGITS, ((NumericType) type).getScale())
                : type instanceof BooleanType ? SqlBodyValue.BOOLEAN : SqlBodyValue.TEXT);
            columns.add(new TableColumn(plan.names().get(i), type, true, null, false, false, false));
        }
        final Expression body = ExpressionEvaluator.parse(plan.expression());
        if (SqlBodyValue.of(body, plan.names(), values) == null) {
            return null;
        }
        return new SqlBodyOverColumns(types, body, new ExpressionEvaluator(new Table("__UDF__", columns, false),
            functions, queryExecutor.getCatalog(), queryExecutor));
    }

    /** Whether the body is read so over arguments of the given types. */
    boolean reads(final List<DataType> given) {
        for (int i = 0; i < types.size(); i++) {
            final DataType type = types.get(i);
            final DataType other = given.get(i);
            if (type != other && (!(type instanceof NumericType) || !(other instanceof NumericType)
                    || ((NumericType) type).getPrecision() != ((NumericType) other).getPrecision()
                    || ((NumericType) type).getScale() != ((NumericType) other).getScale())) {
                return false;
            }
        }
        return true;
    }

    /** What the body answers over the arguments' values. */
    Object answer(final Object[] values) {
        return evaluator.evaluate(body, new Row(values));
    }

    /**
     * The types a body reads its arguments at, and the arguments' values at them, or null for arguments that are
     * written out.
     *
     * @param parameters the function's parameters
     * @param args       the arguments, converted to the parameters' types
     * @param given      the arguments as the caller passed them
     * @param written    the arguments' static types, or null where they are not known
     * @param values     receives the values
     * @return the types, or null
     */
    static List<DataType> typesOf(final List<Parameter> parameters, final List<Object> args, final List<Object> given,
                                  final List<DataType> written, final Object[] values) {
        if (written == null || args.size() != parameters.size() || written.size() != parameters.size()) {
            return null;
        }
        final List<DataType> types = new ArrayList<DataType>(args.size());
        for (int i = 0; i < args.size(); i++) {
            final DataType declared = parameters.get(i).getDataType();
            final Object value = args.get(i);
            if (isText(declared) && (value == null || value instanceof String)) {
                values[i] = value;
                types.add(StringType.VARCHAR);
            } else if (declared instanceof BooleanType && (value == null || value instanceof Boolean)) {
                values[i] = value;
                types.add(BooleanType.BOOLEAN);
            } else if (SqlBodyValue.isPlainNumber(declared)) {
                final NumericType type = value == null ? (NumericType) declared
                    : given.get(i) == value && SqlBodyValue.isPlainNumber(written.get(i))
                        ? numberType((Number) value, (NumericType) declared, (NumericType) written.get(i), values, i)
                    : null;
                if (type == null) {
                    return null;
                }
                types.add(type);
            } else {
                return null;
            }
        }
        return types;
    }

    /** Whether a type is a text's own, no UUID's. */
    static boolean isText(final DataType type) {
        return type instanceof StringType && !(type instanceof UuidType);
    }

    /**
     * The type a number is read at, its value there put in place: its own type where the scale is the parameter's or
     * larger, else the parameter's scale over the wider of the two whole parts; null for one written out.
     */
    private static NumericType numberType(final Number value, final NumericType declared, final NumericType written,
                                          final Object[] values, final int index) {
        final BigDecimal exact;
        if (value instanceof BigDecimal) {
            exact = (BigDecimal) value;
        } else if (value instanceof Long || value instanceof Integer) {
            exact = BigDecimal.valueOf(value.longValue());
        } else {
            return null;
        }
        final int scale = Math.max(written.getScale(), declared.getScale());
        final int whole = exact.precision() - exact.scale();
        if (exact.scale() < 0 || exact.scale() > scale || whole > SqlBodyValue.ARGUMENT_DIGITS
                || whole > written.getPrecision() - written.getScale() && exact.signum() != 0) {
            return null;
        }
        // The digits of a literal's own type are read as the literal, any other number at its type's scale.
        final boolean literal = written.getScale() >= declared.getScale() && written.getScale() == exact.scale()
            && written.getPrecision() == Math.max(1, exact.precision())
            && exact.stripTrailingZeros().scale() == exact.scale();
        values[index] = !literal ? exact.setScale(scale) : scale == 0 ? (Object) Long.valueOf(exact.longValue()) : exact;
        if (scale == written.getScale()) {
            return written;
        }
        return new NumericType("NUMBER", Math.min(38, Math.max(declared.getPrecision() - declared.getScale(),
            written.getPrecision() - written.getScale()) + scale), scale);
    }
}
