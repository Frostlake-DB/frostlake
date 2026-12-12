/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A SQL function's query body that selects one value and reads nothing: {@code SELECT <expression>} with no FROM
 * and no clause after it. Such a body answers what its expression answers, so a call evaluates the expression
 * rather than planning and running a statement of one row each time it is called.
 */
public final class BareValueBodies {

    /** A body that is no such query. */
    private static final String NONE = "";

    /** How many bodies are kept before they are read anew. */
    private static final int KEPT = 4096;

    /** What each body's one value is written as, or {@link #NONE}. */
    private static final Map<String, String> VALUES = new ConcurrentHashMap<String, String>();

    private BareValueBodies() {
    }

    /**
     * The expression a query body selects as its one value.
     *
     * @param body      the body, a query
     * @param functions the functions, which tell an aggregate from a value's function
     * @return the expression's text, or null where the body reads rows, selects more or fewer than one value,
     *     groups, orders, limits, combines queries, or holds an aggregate, a window or a query of its own
     */
    public static String valueOf(final String body, final FunctionRegistry functions) {
        final String known = VALUES.get(body);
        if (known != null) {
            return known.isEmpty() ? null : known;
        }
        String value;
        try {
            value = read(body, functions);
        } catch (final RuntimeException unreadable) {
            value = null;
        }
        if (VALUES.size() >= KEPT) {
            VALUES.clear();
        }
        VALUES.put(body, value == null ? NONE : value);
        return value;
    }

    private static String read(final String body, final FunctionRegistry functions) {
        final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(body);
        if (script.flowChain().size() != 1 || script.flowChain().get(0).statement().size() != 1) {
            return null;
        }
        final FrostlakeParser.QueryStatementContext query =
            script.flowChain().get(0).statement().get(0).queryStatement();
        if (query == null || query.forUpdateClause() != null) {
            return null;
        }
        final FrostlakeParser.SelectStatementContext select = query.selectStatement();
        if (select.withClause() != null || select.selectOperand().size() != 1 || !select.setOperator().isEmpty()
                || select.orderByClause() != null || select.limitClause() != null || select.fetchClause() != null) {
            return null;
        }
        final FrostlakeParser.SelectClauseContext clause = select.selectOperand(0).selectClause();
        if (clause == null || clause.DISTINCT() != null || clause.ALL() != null || clause.topClause() != null
                || clause.intoClause() != null || clause.FROM() != null || clause.whereClause() != null
                || clause.connectByClause() != null || clause.groupByClause() != null
                || clause.havingClause() != null || clause.qualifyClause() != null
                || clause.selectList().selectItem().size() != 1
                || !(clause.selectList().selectItem(0) instanceof FrostlakeParser.ExprItemContext)) {
            return null;
        }
        final FrostlakeParser.BooleanExprContext value =
            ((FrostlakeParser.ExprItemContext) clause.selectList().selectItem(0)).booleanExpr();
        if (readsBeyondItsValues(value) || UnreadColumnPruning.containsAggregate(value, functions)) {
            return null;
        }
        return ParseTreeText.getOriginalText(value);
    }

    /** Whether an expression holds a query of its own or a window, which a statement plans. */
    private static boolean readsBeyondItsValues(final ParseTree node) {
        if (node instanceof FrostlakeParser.SelectStatementContext
                || node instanceof FrostlakeParser.OverClauseContext) {
            return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (readsBeyondItsValues(node.getChild(i))) {
                return true;
            }
        }
        return false;
    }
}
