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

import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.StatementCanceledException;
import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.storage.Row;
import dev.frostlake.types.DataType;
import java.util.ArrayList;
import java.util.List;

/**
 * The evaluator the calls one place makes of a SQL function are evaluated by, one after another, as one evaluator
 * reads a query's rows: over the arguments as a row's columns where the body may be read so, else over the body with
 * its arguments written out. There each call's expression is made of nodes of its own, and an evaluator remembers what
 * it settles of a node, so one is let go after a number of calls.
 */
final class SqlBodyEvaluator {

    private static final int CALLS = 64;

    /** How many ways the arguments' types are told apart before the arguments are written out. */
    private static final int WAYS = 8;

    private ExpressionEvaluator evaluator;

    private int left;

    /** The body over arguments of the types met so far, the ones met last first. */
    private final List<SqlBodyOverColumns> overColumns = new ArrayList<SqlBodyOverColumns>();

    /** Whether the body answers a call over its arguments' columns still: until one such call fails. */
    private boolean columns = true;

    /**
     * What the body answers over its arguments read as a row's columns.
     *
     * @param plan          the body's plan, which may be read so
     * @param args          the arguments, converted to the parameters' types
     * @param given         the arguments as the caller passed them
     * @param written       the arguments' static types, or null where they are not known
     * @param functions     the functions
     * @param queryExecutor runs the statement
     * @return the answer, or {@link SqlBodyOverColumns#NOT_TAKEN} for a call whose arguments are to be written out
     */
    Object overColumns(final SqlBodyPlan plan, final List<Object> args, final List<Object> given,
                       final List<DataType> written, final FunctionRegistry functions,
                       final QueryExecutor queryExecutor) {
        if (!columns) {
            return SqlBodyOverColumns.NOT_TAKEN;
        }
        final Object[] values = new Object[args.size()];
        final List<DataType> types = SqlBodyOverColumns.typesOf(plan.parameters(), args, given, written, values);
        if (types == null) {
            return SqlBodyOverColumns.NOT_TAKEN;
        }
        SqlBodyOverColumns body = null;
        for (int i = 0; body == null && i < overColumns.size(); i++) {
            if (overColumns.get(i).reads(types)) {
                body = overColumns.get(i);
            }
        }
        if (body == null && overColumns.size() < WAYS) {
            body = SqlBodyOverColumns.of(plan, types, functions, queryExecutor);
            if (body == null) {
                columns = false;
            } else {
                overColumns.add(body);
            }
        }
        if (body == null) {
            return SqlBodyOverColumns.NOT_TAKEN;
        }
        try {
            return body.answer(values);
        } catch (final RuntimeException refused) {
            if (StatementCanceledException.endsStatement(refused)) {
                throw refused;
            }
            // The body with its arguments written out answers, or refuses, in its own words.
            columns = false;
            return SqlBodyOverColumns.NOT_TAKEN;
        }
    }

    /** Whether another call may be evaluated by it. */
    boolean isOpen() {
        return left > 0;
    }

    /** Takes a fresh evaluator for the calls to come. */
    void open(final ExpressionEvaluator fresh) {
        evaluator = fresh;
        left = CALLS;
    }

    /**
     * What the body answers over one call's arguments; a call that fails is the evaluator's last.
     *
     * @param expression the body's expression over the arguments
     * @param arguments  the arguments, bound beside it
     * @return the answer
     */
    Object evaluate(final Expression expression, final Row arguments) {
        final int after = left - 1;
        left = 0;
        final Object answer = evaluator.evaluate(expression, arguments);
        left = after;
        return answer;
    }
}
