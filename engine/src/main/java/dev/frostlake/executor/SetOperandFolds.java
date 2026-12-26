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
import dev.frostlake.executor.expressions.CastExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.LiteralExpression;
import dev.frostlake.executor.expressions.SubqueryExpression;
import dev.frostlake.executor.expressions.UnaryOperationExpression;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.types.NumericType;
import org.antlr.v4.runtime.ParserRuleContext;

import java.util.List;

/**
 * The constant arithmetic of a set operation's operands, folded once the operation's column types are known. The
 * operation coerces each operand's column to its own type, and an item under that coercion waits for a row:
 * {@code SELECT <product> FROM t WHERE 1 = 0 UNION ALL SELECT 1} answers 1.000000, as it does beside an operand of
 * the product's own type. Two cases fold while the statement compiles (all live-verified):
 *
 * <ul>
 *   <li>a column every operand writes as the one same item, token for token: {@code SELECT <product> … UNION ALL
 *       SELECT <product> …} is refused as the product alone is, under every operator, where a third operand of
 *       another item leaves it to the row;</li>
 *   <li>the first operand of a chain of EXCEPT, MINUS and INTERSECT with no UNION in it, whose rows the operation
 *       answers as they are, where the operation's column is an exact NUMBER: {@code SELECT <product> … EXCEPT
 *       SELECT 1}, {@code … EXCEPT SELECT 'a'} and {@code … EXCEPT SELECT NULL} are refused, {@code … EXCEPT
 *       SELECT 1.5::FLOAT}, {@code … EXCEPT SELECT 1.5::DECFLOAT} and {@code … INTERSECT SELECT 1 UNION ALL
 *       SELECT 2} answer.</li>
 * </ul>
 *
 * <p>Only an item of literals, casts, signs, operators and scalar subqueries is folded here, and only in an operand
 * that is one SELECT listing no star, inside parentheses or not, whose items line up with the columns.
 */
final class SetOperandFolds {

    private SetOperandFolds() {
    }

    /**
     * Folds the operands' items each column folds.
     *
     * @param operands   the set operation's operands
     * @param operators  the set operation's operators
     * @param reconciled the operation's columns, their types settled
     * @param scope      an evaluator of no relation, which folds the items
     */
    static void judge(final List<FrostlakeParser.SelectOperandContext> operands,
                      final List<FrostlakeParser.SetOperatorContext> operators,
                      final List<ResultSetColumn> reconciled, final ExpressionEvaluator scope) {
        if (RelationShapeOnly.isActive() || UnfoldedBody.isActive() || reconciled == null || operands.isEmpty()) {
            return;
        }
        boolean subtractive = !operators.isEmpty();
        for (final FrostlakeParser.SetOperatorContext operator : operators) {
            subtractive &= operator.UNION() == null;
        }
        for (int column = 0; column < reconciled.size(); column++) {
            final String shared = sharedItemText(operands, column);
            if (shared != null) {
                for (final FrostlakeParser.SelectOperandContext operand : operands) {
                    judgeItem(operand, column, scope);
                }
            } else if (subtractive && NumericType.isExactNumber(reconciled.get(column).getStaticType())) {
                judgeItem(operands.get(0), column, scope);
            }
        }
    }

    private static void judgeItem(final FrostlakeParser.SelectOperandContext operand, final int column,
                                  final ExpressionEvaluator scope) {
        final Expression item = constantItem(operand, column);
        if (item != null) {
            scope.judgeSelectItemFold(item);
        }
    }

    /** The text every operand writes its item of the column as, where they all write the one same item; else null. */
    private static String sharedItemText(final List<FrostlakeParser.SelectOperandContext> operands,
                                         final int column) {
        String shared = null;
        for (final FrostlakeParser.SelectOperandContext operand : operands) {
            final ParserRuleContext item = itemOf(operand, column);
            if (item == null) {
                return null;
            }
            final String text = item.getText();
            if (shared == null) {
                shared = text;
            } else if (!shared.equals(text)) {
                return null;
            }
        }
        return shared;
    }

    /** The operand's item of the column where the operand is one SELECT listing no star; null otherwise. */
    private static ParserRuleContext itemOf(final FrostlakeParser.SelectOperandContext operand,
                                            final int column) {
        final FrostlakeParser.SelectClauseContext select = soleSelect(operand);
        if (select == null || select.selectList() == null) {
            return null;
        }
        final List<FrostlakeParser.SelectItemContext> items = select.selectList().selectItem();
        for (final FrostlakeParser.SelectItemContext each : items) {
            if (!SelectItemAccessors.isExprItem(each) || SelectItemAccessors.getItemExpression(each) == null) {
                return null;
            }
        }
        return column < items.size() ? SelectItemAccessors.getItemExpression(items.get(column)) : null;
    }

    /** The one SELECT an operand is, inside any parentheses around it; null for any other operand. */
    private static FrostlakeParser.SelectClauseContext soleSelect(final FrostlakeParser.SelectOperandContext operand) {
        FrostlakeParser.SelectOperandContext level = operand;
        while (level.selectStatement() != null) {
            final FrostlakeParser.SelectStatementContext statement = level.selectStatement();
            if (statement.withClause() != null || statement.selectOperand().size() != 1
                    || statement.orderByClause() != null || statement.limitClause() != null
                    || statement.fetchClause() != null) {
                return null;
            }
            level = statement.selectOperand(0);
        }
        return level.selectClause();
    }

    /** The operand's item of the column, parsed, where it is written of constants; null otherwise. */
    private static Expression constantItem(final FrostlakeParser.SelectOperandContext operand, final int column) {
        final ParserRuleContext written = itemOf(operand, column);
        if (written == null) {
            return null;
        }
        final Expression item;
        try {
            item = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(written));
        } catch (final RuntimeException unparsed) {
            return null;
        }
        return writtenOfConstants(item) ? item : null;
    }

    private static boolean writtenOfConstants(final Expression expr) {
        if (expr instanceof LiteralExpression || expr instanceof SubqueryExpression) {
            return true;
        }
        if (expr instanceof CastExpression) {
            return writtenOfConstants(((CastExpression) expr).getExpression());
        }
        if (expr instanceof UnaryOperationExpression) {
            return writtenOfConstants(((UnaryOperationExpression) expr).getOperand());
        }
        if (expr instanceof BinaryOperationExpression) {
            return writtenOfConstants(((BinaryOperationExpression) expr).getLeft())
                && writtenOfConstants(((BinaryOperationExpression) expr).getRight());
        }
        return false;
    }
}
