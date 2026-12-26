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

package dev.frostlake.executor.operators;

import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.ValueComparisons;
import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.Row;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The order an ORDER BY of plain columns puts a select list's rows in before its items are computed: the account
 * sorts by the stored columns first and computes the other items over the sorted rows, which tells which row's fault is
 * met first. {@code SELECT column1::NUMBER(10,4) c, column2 FROM VALUES (7654321.4321, 2), (1234567.1234, 1) ORDER BY
 * column2} names 1234567.1234 (live-verified).
 */
public final class ProjectionOrder {

    private final List<Expression> keys = new ArrayList<>();
    private final List<Boolean> ascending = new ArrayList<>();
    private final List<Boolean> nullsFirst = new ArrayList<>();

    private ProjectionOrder() {
    }

    /**
     * @param clause      the select
     * @param expressions its items' expressions
     * @param aliases     its items' names, null for one that has none
     * @return the order, or null where the select is one of several, deduplicates, limits its rows, has no ORDER BY,
     *     or orders by anything but its columns
     */
    public static ProjectionOrder of(final FrostlakeParser.SelectClauseContext clause, final List<String> expressions,
                                     final List<String> aliases) {
        final FrostlakeParser.SelectStatementContext statement =
            clause.getParent() instanceof FrostlakeParser.SelectOperandContext
                && clause.getParent().getParent() instanceof FrostlakeParser.SelectStatementContext
                ? (FrostlakeParser.SelectStatementContext) clause.getParent().getParent() : null;
        if (statement == null || statement.orderByClause() == null || statement.selectOperand().size() != 1
                || statement.limitClause() != null || statement.fetchClause() != null || clause.topClause() != null
                || clause.DISTINCT() != null) {
            return null;
        }
        final ProjectionOrder order = new ProjectionOrder();
        for (final FrostlakeParser.OrderItemContext item : statement.orderByClause().orderItem()) {
            if (item.booleanExpr() == null) {
                return null;
            }
            final Expression key = columnOf(item, expressions, aliases);
            if (key == null) {
                return null;
            }
            order.keys.add(key);
            order.ascending.add(item.DESC() == null);
            order.nullsFirst.add(ValueComparisons.nullsFirstFlag(item));
        }
        return order.keys.isEmpty() ? null : order;
    }

    /** The column an ORDER BY key reads, itself or as the item it names; null for a key that is computed. */
    private static Expression columnOf(final FrostlakeParser.OrderItemContext item, final List<String> expressions,
                                       final List<String> aliases) {
        final Expression key = ExpressionEvaluator.parse(ParseTreeText.getOriginalText(item.booleanExpr()));
        if (!(key instanceof ColumnReferenceExpression)) {
            return null;
        }
        final String name = ((ColumnReferenceExpression) key).getColumnName().toUpperCase(Locale.ROOT);
        for (int i = 0; i < aliases.size(); i++) {
            if (aliases.get(i) != null && name.equals(aliases.get(i).toUpperCase(Locale.ROOT))) {
                final Expression named = ExpressionEvaluator.parse(expressions.get(i).trim());
                return named instanceof ColumnReferenceExpression ? named : null;
            }
        }
        return key;
    }

    /**
     * @param rows      the rows as they came
     * @param evaluator reads a key of a row
     * @return the rows in the order's sequence, equal ones as they came
     */
    List<Row> sorted(final List<Row> rows, final RowExpressionEvaluator evaluator) {
        final List<Row> sorted = new ArrayList<>(rows);
        Collections.sort(sorted, new Comparator<Row>() {
            @Override
            public int compare(final Row one, final Row other) {
                for (int k = 0; k < keys.size(); k++) {
                    final int order = ValueComparisons.compareOrderKey(evaluator.evaluate(keys.get(k), one),
                        evaluator.evaluate(keys.get(k), other), ascending.get(k).booleanValue(), nullsFirst.get(k));
                    if (order != 0) {
                        return order;
                    }
                }
                return 0;
            }
        });
        return sorted;
    }
}
