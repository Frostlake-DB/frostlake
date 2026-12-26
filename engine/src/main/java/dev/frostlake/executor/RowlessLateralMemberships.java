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

import java.util.HashSet;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

import dev.frostlake.executor.expressions.UnsupportedSubqueryException;
import dev.frostlake.parser.FrostlakeParser;

/**
 * The memberships in the select list of a select over no stored relation whose query joins a lateral query (see
 * {@link CorrelatedSubqueryRule#refusesBesideLateralQuery}): {@code SELECT 1 IN (SELECT l.v FROM u y, LATERAL (SELECT
 * y.k v) l)} without FROM, and {@code x.n IN (…)} over a derived table without FROM of its own, {@code (SELECT 1 n) x},
 * are refused at no place (live-verified).
 */
final class RowlessLateralMemberships {

    private RowlessLateralMemberships() {
    }

    /**
     * @param executor the executor
     * @param clause   the select
     * @return the refusal, or null where the select reads a relation of rows or holds no such membership
     */
    static RuntimeException refusal(final QueryExecutor executor, final FrostlakeParser.SelectClauseContext clause) {
        final FrostlakeParser.TableExpressionContext from = clause.tableExpression();
        if (from != null && !readsRowlessDerived(from)) {
            return null;
        }
        final CorrelatedSubqueryRule rule = new CorrelatedSubqueryRule(executor, new HashSet<String>());
        return refuses(rule, clause.selectList())
            ? new UnsupportedSubqueryException(
                SqlCompilationError.of("Unsupported subquery type cannot be evaluated"))
            : null;
    }

    /** Whether a FROM reads one derived table alone whose one select has no FROM. */
    private static boolean readsRowlessDerived(final FrostlakeParser.TableExpressionContext from) {
        if (!from.joinClause().isEmpty() || from.tableReference().size() != 1
                || from.tableReference(0).tableSource() == null
                || from.tableReference(0).tableSource().selectStatement() == null) {
            return false;
        }
        final FrostlakeParser.SelectClauseContext derived =
            CorrelatedSubqueryRule.mainClause(from.tableReference(0).tableSource().selectStatement());
        return derived != null && derived.FROM() == null;
    }

    private static boolean refuses(final CorrelatedSubqueryRule rule, final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return false;
        }
        if (node instanceof FrostlakeParser.InSubqueryExprContext && rule.refusesBesideLateralQuery(
                (ParserRuleContext) node, ((FrostlakeParser.InSubqueryExprContext) node).selectStatement(), true)) {
            return true;
        }
        for (int i = 0; node != null && i < node.getChildCount(); i++) {
            if (refuses(rule, node.getChild(i))) {
                return true;
            }
        }
        return false;
    }
}
