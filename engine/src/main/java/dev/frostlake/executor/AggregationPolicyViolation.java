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

import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.tree.ParseTree;

import java.util.List;

/**
 * The refusal of a query an aggregation policy does not allow. It is a type of its own, so that a statement holding
 * several queries raises the refusal of the one judged first, and so that the relation a column list names can report
 * an offending item under the name the list gives it.
 */
public final class AggregationPolicyViolation extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient FrostlakeParser.SelectClauseContext select;

    private final int item;

    private AggregationPolicyViolation(final String detail, final FrostlakeParser.SelectClauseContext select,
                                       final int item) {
        super(SqlCompilationError.PREFIX + " " + detail);
        this.select = select;
        this.item = item;
    }

    /** The refusal of a statement that hands out rows a policy lets be read aggregated alone. */
    static AggregationPolicyViolation required() {
        return new AggregationPolicyViolation("Aggregation policy violation: aggregation required.", null, -1);
    }

    /** The refusal of a subquery that hands such rows to the expression it stands in. */
    public static AggregationPolicyViolation requiredInSubquery() {
        return new AggregationPolicyViolation("Aggregation policy violation: aggregation required in subquery.", null,
            -1);
    }

    /** The refusal of a membership test or an EXISTS over a DISTINCT that is not written as a grouping. */
    public static AggregationPolicyViolation distinctSubquery() {
        return new AggregationPolicyViolation("Aggregation policy unsupported query pattern: use GROUP BY instead of"
            + " DISTINCT in subquery.", null, -1);
    }

    /**
     * The refusal of a construct no policed relation may be read through.
     *
     * @param construct the construct as the refusal names it, {@code PIVOT}
     */
    static AggregationPolicyViolation unsupported(final String construct) {
        return new AggregationPolicyViolation("Aggregation with " + construct
            + " is not supported when the datasets have aggregation constraint attached.", null, -1);
    }

    /**
     * The refusal of an expression that could show one row's own value.
     *
     * @param text   the expression as the refusal spells it
     * @param select the select it is an item of, or null for another clause's
     * @param item   the item's index in the select list, or -1
     */
    static AggregationPolicyViolation leaking(final String text, final FrostlakeParser.SelectClauseContext select,
                                              final int item) {
        return new AggregationPolicyViolation(text + " violated Aggregation Policy.", select, item);
    }

    /**
     * This refusal as a relation with a column list reports it: an item of the relation's own select list takes the
     * name the list gives its column.
     *
     * @param body    the relation's query
     * @param columns the names of the column list, or null for none
     * @return the refusal to raise
     */
    AggregationPolicyViolation named(final FrostlakeParser.SelectStatementContext body,
                                     final List<String> columns) {
        if (columns == null || select == null || item < 0 || item >= columns.size() || !isFirstSelectOf(body)) {
            return this;
        }
        return leaking(columns.get(item), select, item);
    }

    private boolean isFirstSelectOf(final FrostlakeParser.SelectStatementContext body) {
        for (ParseTree node = select; node != null; node = node.getParent()) {
            if (node == body) {
                return body.selectOperand(0).selectClause() == select;
            }
        }
        return false;
    }
}
