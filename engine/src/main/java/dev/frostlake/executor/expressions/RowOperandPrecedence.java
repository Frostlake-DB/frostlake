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

import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.ParserRuleContext;

/**
 * Which operator a ROW of two values or more belongs to.
 *
 * <p>The grammar reads {@code (1, 2) = (1, 2)} and {@code (1, 2) IN (…)} as finished units, whatever stands beside
 * them. The account reads the ROW as the value it is, so an operator that binds tighter than a comparison takes the
 * ROW beside it, and a comparison-level operator written before takes it first, from the left:
 *
 * <pre>
 *   (1, 2) = (1, 2)::VARCHAR   is (1, 2) = ((1, 2)::VARCHAR)     refused: a ROW has no cast
 *   (1, 2) = (1, 2) + 1        is (1, 2) = ((1, 2) + 1)          refused at the +, (ROW(…), NUMBER(1,0))
 *   1 + (1, 2) = (1, 2)        is (1 + (1, 2)) = (1, 2)          refused at the +, (NUMBER(1,0), ROW(…))
 *   TRUE = (1, 2) = (1, 2)     is (TRUE = (1, 2)) = (1, 2)       refused at the first =
 * </pre>
 *
 * The AST builder asks here where such a unit stands and hands the operator the ROW alone.
 */
final class RowOperandPrecedence {

    private RowOperandPrecedence() {
    }

    /**
     * Whether the operator written after a comparison of rows takes the right ROW alone: {@code (1, 2) = (1, 2) + 1}.
     *
     * @param unit the comparison as the grammar read it
     * @return true when the operator binds tighter than the comparison
     */
    static boolean givesUpItsRightRow(final FrostlakeParser.RowComparisonExprContext unit) {
        final ParserRuleContext above = unit.getParent();
        if (above instanceof FrostlakeParser.DivExprContext) {
            return ((FrostlakeParser.DivExprContext) above).expression(0) == unit;
        }
        return above instanceof FrostlakeParser.ExpressionContext
            && ComparisonLevelChain.valueOperand((FrostlakeParser.ExpressionContext) above) == unit;
    }

    /**
     * Whether the operator written before a unit that opens with a ROW takes that ROW alone: {@code 1 + (1, 2) =
     * (1, 2)}, or {@code TRUE = (1, 2) = (1, 2)}, where the operators share a level and are read from the left.
     *
     * @param unit the comparison or membership test as the grammar read it
     * @return true when the operator before it takes the ROW
     */
    static boolean givesUpItsLeftRow(final FrostlakeParser.ExpressionContext unit) {
        final ParserRuleContext above = unit.getParent();
        if (above instanceof FrostlakeParser.AdditiveExprContext) {
            return ((FrostlakeParser.AdditiveExprContext) above).expression(1) == unit;
        }
        if (above instanceof FrostlakeParser.MultiplicativeExprContext) {
            return ((FrostlakeParser.MultiplicativeExprContext) above).expression(1) == unit;
        }
        if (above instanceof FrostlakeParser.DivExprContext) {
            return ((FrostlakeParser.DivExprContext) above).expression(1) == unit;
        }
        if (above instanceof FrostlakeParser.IsDistinctExprContext) {
            return ((FrostlakeParser.IsDistinctExprContext) above).expression(1) == unit;
        }
        return above instanceof FrostlakeParser.UnaryExprContext
            || above instanceof FrostlakeParser.ExpressionContext
                && ComparisonLevelChain.openRightOperand((FrostlakeParser.ExpressionContext) above) == unit;
    }

    /**
     * Whether an expression is a unit the grammar read whole that opens with a ROW.
     *
     * @param written the parsed expression
     * @return true for a comparison or a membership test of a ROW
     */
    static boolean opensWithARow(final FrostlakeParser.ExpressionContext written) {
        return written instanceof FrostlakeParser.RowComparisonExprContext
            || written instanceof FrostlakeParser.RowScalarComparisonExprContext
            || written instanceof FrostlakeParser.TupleInListExprContext
            || written instanceof FrostlakeParser.TupleInFlatListExprContext
            || written instanceof FrostlakeParser.TupleInSubqueryExprContext;
    }
}
