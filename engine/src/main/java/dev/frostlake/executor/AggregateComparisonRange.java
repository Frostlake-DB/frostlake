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

import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.values.ValueRange;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Whether the statistics rule an equality with a subquery's aggregate out on every row: a MIN or a MAX lies within its
 * argument's interval whichever rows its query keeps, and what the item computes of them within the interval that
 * makes. {@code i.k = (SELECT MAX(k) + MIN(k) FROM one WHERE one.k = (SELECT MAX(k) FROM nn WHERE nn.k = i.k))} over
 * an {@code i.k} of 1 to 3 and a {@code one.k} of 2 compares with 4 at most and at least, so its query prunes the scan
 * and is answered, where {@code MAX(k) + 1} and {@code MAX(k)} meet the interval and are refused (live-verified).
 */
final class AggregateComparisonRange {

    private final QueryExecutor executor;

    AggregateComparisonRange(final QueryExecutor executor) {
        this.executor = executor;
    }

    /**
     * @param conjunct  a conjunct of the outer query's filter
     * @param relations the outer query's stored relations, keyed by the name it reaches each by
     * @return whether the conjunct is an equality no row satisfies
     */
    boolean rulesOut(final FrostlakeParser.BooleanExprContext conjunct, final Map<String, Table> relations) {
        final FrostlakeParser.ExpressionContext condition = conjunct instanceof FrostlakeParser.ValueExprContext
            ? ((FrostlakeParser.ValueExprContext) conjunct).expression() : null;
        if (!(condition instanceof FrostlakeParser.ComparisonExprContext)
                || ((FrostlakeParser.ComparisonExprContext) condition).op.getType() != FrostlakeLexer.EQ) {
            return false;
        }
        final FrostlakeParser.ExpressionContext left = ((FrostlakeParser.ComparisonExprContext) condition).expression(0);
        final FrostlakeParser.ExpressionContext right = ((FrostlakeParser.ComparisonExprContext) condition).expression(1);
        final boolean queryLeads = left instanceof FrostlakeParser.ScalarSubqueryExprContext;
        final FrostlakeParser.ExpressionContext query = queryLeads ? left : right;
        final FrostlakeParser.ExpressionContext other = queryLeads ? right : left;
        if (!(query instanceof FrostlakeParser.ScalarSubqueryExprContext)
                || other instanceof FrostlakeParser.ScalarSubqueryExprContext) {
            return false;
        }
        final ValueRange answered = itemRange(CorrelatedSubqueryRule.mainClause(
            ((FrostlakeParser.ScalarSubqueryExprContext) query).selectStatement()));
        if (answered == null) {
            return false;
        }
        final ValueRange compared =
            new CorrelatedFilterFold(executor, relations).rangeOf(ParseTreeText.getOriginalText(other));
        return compared != null && Boolean.FALSE.equals(compared.equalTo(answered));
    }

    /** The interval of the one item of an ungrouped select over stored tables, or null where it is not known. */
    private ValueRange itemRange(final FrostlakeParser.SelectClauseContext clause) {
        if (clause == null || clause.groupByClause() != null || clause.tableExpression() == null
                || !clause.tableExpression().joinClause().isEmpty() || clause.selectList() == null
                || clause.selectList().selectItem().size() != 1
                || !(clause.selectList().selectItem(0) instanceof FrostlakeParser.ExprItemContext)) {
            return null;
        }
        final CorrelatedSubqueryRule names = new CorrelatedSubqueryRule(executor, new HashSet<String>());
        final Map<String, Table> own = new HashMap<>();
        for (final FrostlakeParser.TableReferenceContext relation : clause.tableExpression().tableReference()) {
            final FrostlakeParser.TableSourceContext source = relation.tableSource();
            final Table table = source == null || source.tableQualifiedName() == null
                || relation.pivotClause() != null || relation.unpivotClause() != null
                || relation.matchRecognizeClause() != null ? null : executor.statisticsTable(source);
            if (table == null) {
                return null;
            }
            final String alias = names.aliasOf(relation);
            own.put(alias != null ? alias : CorrelatedSubqueryRule.lastNamePart(source.tableQualifiedName()), table);
        }
        final FrostlakeParser.BooleanExprContext item =
            ((FrostlakeParser.ExprItemContext) clause.selectList().selectItem(0)).booleanExpr();
        return item instanceof FrostlakeParser.ValueExprContext
            ? rangeOf(((FrostlakeParser.ValueExprContext) item).expression(), new CorrelatedFilterFold(executor, own))
            : null;
    }

    /** The interval of MIN and MAX calls and constants under plus, minus and times; null for anything else. */
    private static ValueRange rangeOf(final FrostlakeParser.ExpressionContext value, final CorrelatedFilterFold fold) {
        if (value instanceof FrostlakeParser.LiteralExprContext) {
            return fold.rangeOf(ParseTreeText.getOriginalText(value));
        }
        if (value instanceof FrostlakeParser.ParenExprContext) {
            final FrostlakeParser.BooleanExprContext inner = ((FrostlakeParser.ParenExprContext) value).booleanExpr();
            return inner instanceof FrostlakeParser.ValueExprContext
                ? rangeOf(((FrostlakeParser.ValueExprContext) inner).expression(), fold) : null;
        }
        if (value instanceof FrostlakeParser.FunctionCallExprContext) {
            return extremeRange((FrostlakeParser.FunctionCallExprContext) value, fold);
        }
        final List<FrostlakeParser.ExpressionContext> operands;
        final int operator;
        if (value instanceof FrostlakeParser.AdditiveExprContext) {
            operands = ((FrostlakeParser.AdditiveExprContext) value).expression();
            operator = ((FrostlakeParser.AdditiveExprContext) value).op.getType();
        } else if (value instanceof FrostlakeParser.MultiplicativeExprContext) {
            operands = ((FrostlakeParser.MultiplicativeExprContext) value).expression();
            operator = ((FrostlakeParser.MultiplicativeExprContext) value).op.getType();
        } else {
            return null;
        }
        final ValueRange left = rangeOf(operands.get(0), fold);
        final ValueRange right = left == null || left.isEmpty() ? null : rangeOf(operands.get(1), fold);
        if (right == null || right.isEmpty()) {
            return null;
        }
        switch (operator) {
            case FrostlakeLexer.PLUS:
                return left.add(right);
            case FrostlakeLexer.MINUS:
                return left.subtract(right);
            case FrostlakeLexer.STAR:
                return left.multiply(right);
            default:
                return null;
        }
    }

    /** The interval of a MIN's or a MAX's one argument, or null for any other call. */
    private static ValueRange extremeRange(final FrostlakeParser.FunctionCallExprContext call,
                                           final CorrelatedFilterFold fold) {
        final String name = call.functionName().getText();
        return call.overClause() == null && ("MIN".equalsIgnoreCase(name) || "MAX".equalsIgnoreCase(name))
                && call.functionArgList() != null && call.functionArgList().functionArg().size() == 1
            ? fold.rangeOf(ParseTreeText.getOriginalText(call.functionArgList().functionArg(0))) : null;
    }
}
