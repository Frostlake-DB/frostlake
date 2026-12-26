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

import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Judges a select that reads relations under aggregation policies by what it is written to show: no value of a single
 * row in its items, its HAVING, its QUALIFY or its ORDER BY, no window over the rows themselves and no grouping set
 * beside another. A clause is refused in the words the plan spells it with, an item as it is written or by its alias.
 */
final class AggregationPolicyJudge {

    private static final String[] RANKING = {"ROW_NUMBER", "RANK", "DENSE_RANK", "NTILE", "PERCENT_RANK", "CUME_DIST"};

    private final QueryExecutor executor;
    private final FrostlakeParser.SelectStatementContext statement;
    private final FrostlakeParser.SelectClauseContext select;
    private final List<Table> relations;
    private final Map<String, Table> aliases;
    private final ExpressionEvaluator typing;

    /**
     * @param executor  the executor
     * @param statement the statement whose ORDER BY sorts the select, or one it is an arm of
     * @param select    the select
     * @param table     the relations joined
     * @param relations the relations the select reads
     * @param aliases   the names it gives them
     */
    AggregationPolicyJudge(final QueryExecutor executor, final FrostlakeParser.SelectStatementContext statement,
                           final FrostlakeParser.SelectClauseContext select, final Table table,
                           final List<Table> relations, final Map<String, Table> aliases) {
        this.executor = executor;
        this.statement = statement.selectOperand().size() == 1 ? statement : null;
        this.select = select;
        this.relations = relations;
        this.aliases = aliases;
        typing = new ExpressionEvaluator(table, executor.getFunctionRegistry(), executor.getCatalog(), executor);
        typing.setMultiTableContext(aliases, relations);
    }

    /**
     * Refuses the select where a policy does.
     *
     * @param grouped  whether it groups, aggregates or is DISTINCT
     * @param grouping whether it groups or aggregates
     */
    void judge(final boolean grouped, final boolean grouping) {
        final List<FrostlakeParser.FunctionCallExprContext> windows = new ArrayList<>();
        executor.windowCallsOf(select.selectList(), windows);
        executor.windowCallsOf(select.qualifyClause(), windows);
        final int unsorted = windows.size();
        executor.windowCallsOf(orderBy(), windows);
        if (!windows.isEmpty() && !grouped) {
            throw AggregationPolicyViolation.unsupported("window functions");
        }
        judgeItems();
        if (select.havingClause() != null) {
            judgeCondition(select.havingClause().booleanExpr());
        }
        if (select.qualifyClause() != null) {
            judgeCondition(select.qualifyClause().booleanExpr());
        }
        judgeSortKeys();
        if (groupingSets(select.groupByClause()) > 1) {
            throw AggregationPolicyViolation.unsupported("grouping sets");
        }
        if (!grouping) {
            rejectRankedDistinct(windows.subList(0, unsorted));
        }
    }

    private FrostlakeParser.OrderByClauseContext orderBy() {
        return statement == null ? null : statement.orderByClause();
    }

    private boolean offends(final ParseTree expression) {
        return new AggregationLeakWalk(executor, typing, relations, aliases).offends(expression);
    }

    private void judgeItems() {
        final List<FrostlakeParser.SelectItemContext> items = select.selectList().selectItem();
        for (int i = 0; i < items.size(); i++) {
            final FrostlakeParser.SelectItemContext item = items.get(i);
            if (!SelectItemAccessors.isExprItem(item)) {
                continue;
            }
            final ParserRuleContext value = SelectItemAccessors.getItemExpression(item);
            if (offends(value)) {
                final String alias = SelectItemAccessors.getItemAlias(item);
                throw AggregationPolicyViolation.leaking(alias != null ? alias
                    : ParseTreeText.getOriginalText(value).toUpperCase(Locale.ROOT), select, i);
            }
        }
    }

    private void judgeCondition(final FrostlakeParser.BooleanExprContext condition) {
        if (offends(condition)) {
            throw AggregationPolicyViolation.leaking(printer(false).spell(
                ExpressionEvaluator.parse(ParseTreeText.getOriginalText(condition))), null, -1);
        }
    }

    private void judgeSortKeys() {
        if (orderBy() == null) {
            return;
        }
        for (final FrostlakeParser.OrderItemContext key : orderBy().orderItem()) {
            if (key.booleanExpr() != null && offends(key.booleanExpr())) {
                throw AggregationPolicyViolation.leaking(PlanExpressionText.sortKey(printer(true).spell(
                    ExpressionEvaluator.parse(ParseTreeText.getOriginalText(key.booleanExpr()))), key.DESC() == null,
                    key.NULLS() == null ? null : Boolean.valueOf(key.FIRST() != null)), null, -1);
            }
        }
    }

    /**
     * Spells a clause as the plan does, each column named by its relation.
     *
     * @param sorted whether the clause is the ORDER BY, which reads an output column by its bare name
     */
    private PlanExpressionText printer(final boolean sorted) {
        final PlanScope scope = new PlanScope(null);
        if (sorted) {
            final List<PlanColumn> outputs = new ArrayList<>();
            for (final FrostlakeParser.SelectItemContext item : select.selectList().selectItem()) {
                final String name = SelectItemAccessors.isExprItem(item) ? outputName(item) : null;
                if (name != null) {
                    outputs.add(column(name, SqlIdentifiers.spellCanonical(name), null));
                }
            }
            final PlanFromItem output = new PlanFromItem("");
            output.bind(outputs);
            scope.add(output);
        }
        for (final Table relation : relations) {
            String key = relation.getName();
            for (final Map.Entry<String, Table> alias : aliases.entrySet()) {
                if (alias.getValue() == relation) {
                    key = alias.getKey();
                }
            }
            final List<PlanColumn> columns = new ArrayList<>();
            for (final TableColumn own : relation.columnsView()) {
                columns.add(column(own.getName(), SqlIdentifiers.spellCanonical(key) + "."
                    + SqlIdentifiers.spellCanonical(own.getName()), own));
            }
            final PlanFromItem item = new PlanFromItem(key);
            item.bind(columns);
            scope.add(item);
        }
        return new PlanExpressionText(scope, executor.getFunctionRegistry(), new IdentifierCallText() {
            @Override
            public String spell(final FunctionCallExpression call) {
                return null;
            }

            @Override
            public void requireArguments(final FunctionCallExpression call, final List<String> argumentTexts) {
                // A call spelled as it is written has nothing to refuse.
            }
        }, null).callAggregates();
    }

    /** The name an item answers to in the ORDER BY: its alias, or its own column's name. */
    private static String outputName(final FrostlakeParser.SelectItemContext item) {
        final String alias = SelectItemAccessors.getItemAlias(item);
        if (alias != null) {
            return alias;
        }
        final FrostlakeParser.ExpressionContext value = SelectItemAccessors.getItemValueExpr(item);
        if (!(value instanceof FrostlakeParser.QualifiedNameExprContext)) {
            return null;
        }
        final FrostlakeParser.QualifiedNameContext name =
            ((FrostlakeParser.QualifiedNameExprContext) value).qualifiedName();
        return name.namePart().isEmpty() ? ParseTreeText.namePartText(name.nameStartPart())
            : ParseTreeText.namePartText(name.namePart(name.namePart().size() - 1));
    }

    private static PlanColumn column(final String name, final String text, final TableColumn typed) {
        return new PlanColumn(name, text, typed == null ? null : typed.getDataType(),
            Collections.<PlanRead>emptyList(), Collections.<String>emptyList(), false);
    }

    /** How many grouping sets a GROUP BY makes, two of them alike counted twice; 1 for a plain one. */
    private static int groupingSets(final FrostlakeParser.GroupByClauseContext groupBy) {
        int sets = 1;
        if (groupBy == null) {
            return sets;
        }
        for (final FrostlakeParser.GroupByElementContext element : groupBy.groupByElement()) {
            if (element.ROLLUP() != null || element.CUBE() != null) {
                return 2;
            }
            if (element.groupingSetList() != null) {
                sets *= Math.max(1, element.groupingSetList().groupingSet().size());
            }
        }
        return sets;
    }

    /** A ranking of the rows a DISTINCT folds is refused for its window. */
    private void rejectRankedDistinct(final List<FrostlakeParser.FunctionCallExprContext> windows) {
        for (final FrostlakeParser.FunctionCallExprContext window : windows) {
            final String name = window.functionName().getText().toUpperCase(Locale.ROOT);
            for (final String ranking : RANKING) {
                if (ranking.equals(name)) {
                    throw new RuntimeException(SqlCompilationError.of("Missing window specification for function ["
                        + name + "(" + rankingArgument(window) + ")]."));
                }
            }
        }
    }

    private String rankingArgument(final FrostlakeParser.FunctionCallExprContext window) {
        if (window.functionArgList() == null) {
            return "";
        }
        final Expression argument = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(window.functionArgList()));
        return "ENSURE_NULLABLE(" + printer(false).spell(argument) + ")";
    }
}
