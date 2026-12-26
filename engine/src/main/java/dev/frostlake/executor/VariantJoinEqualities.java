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
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.VariantType;

import java.util.List;
import java.util.Map;

/**
 * The join conditions that key two VARIANTs by their exact value although they are not written as one equality of two
 * columns (live-verified). With 12345678901234567890 on one side and the DOUBLE it rounds to on the other,
 * {@code ja.v = jb.v OR ja.n = 99} joins nothing where no {@code n} is 99, as the statistics leave the equality alone;
 * neither does {@code ja.v = jb.v::FLOAT}, whose cast is taken off a VARIANT to be compared as one again.
 */
final class VariantJoinEqualities {

    private VariantJoinEqualities() {
    }

    /**
     * The condition without the arms of an OR the statistics prove TRUE for no row, where what stands is an equality
     * of two VARIANTs; the condition itself otherwise.
     */
    static Expression standing(final Expression condition, final Table left, final Table right,
                               final Map<String, Table> aliases, final List<Table> tables, final QueryExecutor executor) {
        if (!isOr(condition)) {
            return condition;
        }
        try {
            final ExpressionEvaluator typing = typing(left, aliases, tables, executor);
            Expression rest = condition;
            while (isOr(rest)) {
                final BinaryOperationExpression either = (BinaryOperationExpression) rest;
                if (typing.filtersEveryRow(either.getRight())) {
                    rest = either.getLeft();
                } else if (typing.filtersEveryRow(either.getLeft())) {
                    rest = either.getRight();
                } else {
                    return condition;
                }
            }
            if (rest instanceof BinaryOperationExpression
                    && ((BinaryOperationExpression) rest).getOperator() == BinaryOperator.EQUAL
                    && typing.inferStaticType(((BinaryOperationExpression) rest).getLeft()) instanceof VariantType
                    && typing.inferStaticType(((BinaryOperationExpression) rest).getRight()) instanceof VariantType) {
                return rest;
            }
            return condition;
        } catch (final RuntimeException untyped) {
            return condition;
        }
    }

    /**
     * A side's key expression as the join keys it: a VARIANT cast to FLOAT beside a VARIANT column is a VARIANT again.
     *
     * @param key         the expression
     * @param other       the relation of the other side
     * @param otherColumn that side's column, or null where it is an expression too
     */
    static Expression keyBeside(final Expression key, final Table other, final int[] otherColumn,
                                final List<Table> tables, final Map<String, Table> aliases,
                                final QueryExecutor executor) {
        if (otherColumn == null || !(key instanceof CastExpression) || ((CastExpression) key).isTryMode()
                || !(other.columnsView().get(otherColumn[1]).getDataType() instanceof VariantType)) {
            return key;
        }
        try {
            final ExpressionEvaluator typing = typing(other, aliases, tables, executor);
            return NumericType.isApproximate(typing.inferStaticType(key))
                && typing.inferStaticType(((CastExpression) key).getExpression()) instanceof VariantType
                ? new CastExpression(key, "VARIANT") : key;
        } catch (final RuntimeException untyped) {
            return key;
        }
    }

    private static boolean isOr(final Expression expression) {
        return expression instanceof BinaryOperationExpression
            && ((BinaryOperationExpression) expression).getOperator() == BinaryOperator.OR;
    }

    private static ExpressionEvaluator typing(final Table first, final Map<String, Table> aliases,
                                              final List<Table> tables, final QueryExecutor executor) {
        final ExpressionEvaluator typing = new ExpressionEvaluator(first, executor.getFunctionRegistry(),
            executor.getCatalog(), executor);
        typing.setMultiTableContext(aliases, tables);
        return typing;
    }
}
