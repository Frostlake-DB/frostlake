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
import dev.frostlake.executor.expressions.CastExpression;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.LiteralType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.DataType;
import dev.frostlake.types.DateTimeType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What the least and the greatest value of a stored column tell about a comparison with a constant, for the families
 * {@link dev.frostlake.values.ValueRange} does not model: a FLOAT, a DATE and an uncollated text column. Over an
 * {@code i.f} whose greatest value is 3.0 no row passes {@code i.f > 100}, so {@code o.k IN (SELECT o.k FROM i WHERE
 * i.f > 100)} is answered without a row, and over texts up to {@code 'b'} the subject {@code IFF(s > 'z', 1, NULL)} is
 * NULL on every row (live-verified).
 */
final class StoredRangeComparisons {

    private StoredRangeComparisons() {
    }

    /**
     * Whether no stored value of a column satisfies a comparison of it with a constant, its NULLs left out.
     *
     * @param executor  the executor whose storage the rows are read from
     * @param relations the relations the column may belong to, by the names it reaches them by
     * @param condition the condition
     * @param noNull    true to ask as well that the column holds no NULL, so the condition is FALSE and never NULL
     * @return true where it is proven; false for any other condition
     */
    static boolean neverHolds(final QueryExecutor executor, final Map<String, Table> relations,
                              final Expression condition, final boolean noNull) {
        if (!(condition instanceof BinaryOperationExpression)) {
            return false;
        }
        final BinaryOperationExpression comparison = (BinaryOperationExpression) condition;
        final boolean columnFirst = comparison.getLeft() instanceof ColumnReferenceExpression;
        final Expression named = columnFirst ? comparison.getLeft() : comparison.getRight();
        final Expression constant = columnFirst ? comparison.getRight() : comparison.getLeft();
        if (!(named instanceof ColumnReferenceExpression) || !CorrelationPlanJudgement.isConstant(constant)) {
            return false;
        }
        final ColumnReferenceExpression column = (ColumnReferenceExpression) named;
        final Table owner = ownerOf(column, relations);
        if (owner == null || !executor.tellsOfColumn(owner, column.getColumnName())) {
            return false;
        }
        final TableColumn declared = owner.getColumn(column.getColumnName());
        if (declared.isVirtual() || declared.getCollation() != null || !models(declared.getDataType())) {
            return false;
        }
        final Object bound;
        try {
            bound = new ExpressionEvaluator(null, executor.getFunctionRegistry(), executor.getCatalog(), executor)
                .evaluate(new CastExpression(constant, declared.getDataType().getName()), null);
        } catch (final RuntimeException unconverted) {
            return false;
        }
        if (bound == null) {
            return false;
        }
        final int index = owner.getColumnIndex(declared.getName());
        boolean held = false;
        boolean below = false;
        boolean above = false;
        for (final Row row : executor.statisticsRowsFor(owner)) {
            final Object value = index < row.size() ? row.getValue(index) : null;
            if (value == null) {
                if (noNull) {
                    return false;
                }
                continue;
            }
            held = true;
            final int order = value instanceof String && bound instanceof String
                ? StoredColumnValues.compareText((String) value, (String) bound)
                : ValueComparisons.compareValues(value, bound);
            if (value instanceof Double && ((Double) value).isNaN()
                    || holds(comparison.getOperator(), columnFirst ? order : -order)) {
                return false;
            }
            below |= order < 0;
            above |= order > 0;
            if (below && above) {
                // Only the bounds are known: a value between them may be there for all they tell.
                return false;
            }
        }
        return held;
    }

    /** Whether an IFF's condition never holds over a column without NULLs and its third argument is NULL. */
    static boolean alwaysNull(final QueryExecutor executor, final Map<String, Table> relations,
                              final Expression value) {
        if (!(value instanceof FunctionCallExpression)) {
            return false;
        }
        final FunctionCallExpression call = (FunctionCallExpression) value;
        final List<Expression> arguments = call.getArguments();
        return "IFF".equalsIgnoreCase(call.getFunctionName()) && arguments.size() == 3
            && arguments.get(2) instanceof LiteralExpression
            && ((LiteralExpression) arguments.get(2)).getType() == LiteralType.NULL
            && neverHolds(executor, relations, arguments.get(0), true);
    }

    /** Whether the values ordered {@code order} against the bound satisfy an operator; true for one not modelled. */
    private static boolean holds(final BinaryOperator operator, final int order) {
        switch (operator) {
            case EQUAL:
                return order == 0;
            case LESS_THAN:
                return order < 0;
            case LESS_THAN_OR_EQUAL:
                return order <= 0;
            case GREATER_THAN:
                return order > 0;
            case GREATER_THAN_OR_EQUAL:
                return order >= 0;
            default:
                return true;
        }
    }

    private static boolean models(final DataType type) {
        return type instanceof StringType || NumericType.isApproximate(type)
            || type instanceof DateTimeType && "DATE".equals(type.getName());
    }

    /** The one stored table a column belongs to, or null. */
    private static Table ownerOf(final ColumnReferenceExpression column, final Map<String, Table> relations) {
        Table owner = null;
        if (column.isQualified()) {
            owner = relations.get(column.getTableName().toUpperCase(Locale.ROOT));
        } else {
            for (final Table relation : new HashSet<>(relations.values())) {
                if (relation != null && relation.hasColumn(column.getColumnName())) {
                    if (owner != null) {
                        return null;
                    }
                    owner = relation;
                }
            }
        }
        return owner != null && owner.residentSource() == owner && owner.hasColumn(column.getColumnName())
            ? owner : null;
    }
}
