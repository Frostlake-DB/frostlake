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

import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.tree.ParseTree;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The subqueries a {@code LATERAL (query)} may not hold. The query is itself run for each row to its left, and an
 * account that plans a correlated subquery as a join has no join to make of one two levels deep. Refused with no place,
 * {@code Unsupported subquery type cannot be evaluated} (live-verified, after a comma and a JOIN alike):
 *
 * <ul>
 *   <li>one that reads the row to the left itself, wherever it stands: a value, an EXISTS and a membership,
 *       {@code LATERAL (SELECT (SELECT MAX(z.k) FROM u z WHERE z.k <= y.k))};</li>
 *   <li>a membership of a value of that row in a lateral query with no FROM, {@code LATERAL (SELECT 1 WHERE y.k IN
 *       (SELECT w.k FROM u w))};</li>
 *   <li>an IN that reads the lateral query's own relation where that query aggregates, {@code LATERAL (SELECT MAX(z.k)
 *       FROM u z WHERE z.k IN (SELECT w.k FROM u w WHERE w.k = z.k))}.</li>
 * </ul>
 *
 * <p>One that reads nothing outside itself, an EXISTS over the lateral query's own relation and a query with no FROM,
 * {@code (SELECT y.k)}, are answered.
 */
final class LateralBodySubqueries {

    private final SourceColumnNames sources;
    private final FunctionRegistry functions;
    private final FrostlakeParser.SelectStatementContext body;
    /** The names of the relations to the left, bare and under their qualifiers, upper-cased. */
    private final Set<String> left;

    private LateralBodySubqueries(final QueryExecutor executor, final FrostlakeParser.SelectStatementContext body,
                                  final Set<String> left) {
        this.sources = new SourceColumnNames(executor);
        this.functions = executor.getFunctionRegistry();
        this.body = body;
        this.left = left;
    }

    /**
     * The refusal of a lateral query for a subquery it holds.
     *
     * @param executor the engine's query executor
     * @param body     the lateral query
     * @param left     the names of the relations to its left, bare and under their qualifiers, upper-cased
     * @return the refusal, or null
     */
    static RuntimeException refusal(final QueryExecutor executor, final FrostlakeParser.SelectStatementContext body,
                                    final Set<String> left) {
        return new LateralBodySubqueries(executor, body, left).refuses(body)
            ? new RuntimeException(SqlCompilationError.of("Unsupported subquery type cannot be evaluated"))
            : null;
    }

    private boolean refuses(final ParseTree node) {
        final FrostlakeParser.SelectStatementContext held = heldBy(node);
        if (held != null) {
            final FrostlakeParser.InSubqueryExprContext in = node instanceof FrostlakeParser.InSubqueryExprContext
                ? (FrostlakeParser.InSubqueryExprContext) node : null;
            if (!isFromless(held) && reads(held, held, true)
                    || isMembership(node) && isFromless(body) && reads(node.getChild(0), held, true)
                    || in != null && in.NOT() == null && selectAround(in) == body && aggregates(body)
                        && reads(held, held, false)) {
                return true;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (refuses(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }

    /** The query an expression holds, or null for one that holds none of its own. */
    private static FrostlakeParser.SelectStatementContext heldBy(final ParseTree node) {
        if (node instanceof FrostlakeParser.ScalarSubqueryExprContext) {
            return ((FrostlakeParser.ScalarSubqueryExprContext) node).selectStatement();
        }
        if (node instanceof FrostlakeParser.ExistsExprContext) {
            return ((FrostlakeParser.ExistsExprContext) node).selectStatement();
        }
        if (node instanceof FrostlakeParser.InSubqueryExprContext) {
            return ((FrostlakeParser.InSubqueryExprContext) node).selectStatement();
        }
        return node instanceof FrostlakeParser.QuantifiedComparisonExprContext
            ? ((FrostlakeParser.QuantifiedComparisonExprContext) node).selectStatement() : null;
    }

    private static boolean isMembership(final ParseTree node) {
        return node instanceof FrostlakeParser.InSubqueryExprContext
            || node instanceof FrostlakeParser.QuantifiedComparisonExprContext;
    }

    /** Whether a query is one select with no FROM. */
    private static boolean isFromless(final FrostlakeParser.SelectStatementContext query) {
        return query.selectOperand().size() == 1 && query.selectOperand(0).selectClause() != null
            && query.selectOperand(0).selectClause().tableExpression() == null;
    }

    /** Whether a query is one select whose list holds an aggregate and that groups by nothing. */
    private boolean aggregates(final FrostlakeParser.SelectStatementContext query) {
        final FrostlakeParser.SelectClauseContext clause = query.selectOperand().size() == 1
            ? query.selectOperand(0).selectClause() : null;
        return clause != null && clause.groupByClause() == null
            && UnreadColumnPruning.containsAggregate(clause.selectList(), functions);
    }

    /**
     * Whether a node names a column of the row to the left, or else of the lateral query's own relations.
     *
     * @param node  the node
     * @param held  the subquery it stands in or beside
     * @param outer whether the row to the left is asked for, and not the lateral query's own
     */
    private boolean reads(final ParseTree node, final FrostlakeParser.SelectStatementContext held,
                          final boolean outer) {
        if (node instanceof FrostlakeParser.QualifiedNameExprContext) {
            final String[] parts = ParseTreeText.qualifiedNameParts(
                ((FrostlakeParser.QualifiedNameExprContext) node).qualifiedName());
            return outer ? namesLeft(node, parts) : namesBody(node, parts, held);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (reads(node.getChild(i), held, outer)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a name is one of the row to the left: offered there, and by no query from its own to the lateral one. */
    private boolean namesLeft(final ParseTree name, final String[] parts) {
        final String column = parts[parts.length - 1];
        final String key = parts.length == 1 ? column : parts[parts.length - 2] + "." + column;
        if (parts.length > 2 || !left.contains(key.toUpperCase(Locale.ROOT))) {
            return false;
        }
        for (ParseTree at = name; at != body.getParent(); at = at.getParent()) {
            if (at instanceof FrostlakeParser.SelectClauseContext
                    && mayAnswer((FrostlakeParser.SelectClauseContext) at, parts)) {
                return false;
            }
        }
        return true;
    }

    /** Whether a name in a subquery is one of the lateral query's own relations. */
    private boolean namesBody(final ParseTree name, final String[] parts,
                              final FrostlakeParser.SelectStatementContext held) {
        for (ParseTree at = name; at != held.getParent(); at = at.getParent()) {
            if (at instanceof FrostlakeParser.SelectClauseContext
                    && mayAnswer((FrostlakeParser.SelectClauseContext) at, parts)) {
                return false;
            }
        }
        final FrostlakeParser.SelectClauseContext own = body.selectOperand(0).selectClause();
        for (final FrostlakeParser.TableSourceContext source : SourceColumnNames.sourcesOf(own)) {
            if (parts.length == 2 ? parts[0].equals(SourceColumnNames.keyOf(source))
                    : parts.length == 1 && sources.carries(source, parts[0])) {
                return true;
            }
        }
        return false;
    }

    /** Whether a select's FROM clause or its aliases may answer a name; one whose columns are not known may. */
    private boolean mayAnswer(final FrostlakeParser.SelectClauseContext select, final String[] parts) {
        final List<FrostlakeParser.TableSourceContext> from = SourceColumnNames.sourcesOf(select);
        for (final FrostlakeParser.TableSourceContext source : from) {
            if (parts.length == 2 ? parts[0].equals(SourceColumnNames.keyOf(source))
                    : sources.mayCarry(source, parts[0])) {
                return true;
            }
        }
        final Set<String> aliases = new HashSet<>();
        for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
            aliases.add(SelectItemAccessors.getItemAlias(item));
        }
        return parts.length == 1 && aliases.contains(parts[0]);
    }

    /** The query an expression stands in. */
    private static FrostlakeParser.SelectStatementContext selectAround(final ParseTree node) {
        ParseTree at = node.getParent();
        while (at != null && !(at instanceof FrostlakeParser.SelectStatementContext)) {
            at = at.getParent();
        }
        return (FrostlakeParser.SelectStatementContext) at;
    }
}
