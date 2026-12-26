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

import dev.frostlake.executor.BareValueBodies;
import dev.frostlake.executor.ExpressionEvaluator;
import dev.frostlake.executor.ParameterReferences;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.Parameter;
import dev.frostlake.types.BooleanType;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * What a SQL function's body says of itself whatever arguments call it: the text a call runs, whether that is a query,
 * a scripting block or an expression, and the expressions its calls were read as (see {@link SqlBodyTemplate}). A
 * function's body and parameters never change, so this is read once for the function and kept with it.
 */
final class SqlBodyPlan {

    /** How many ways of writing the arguments are kept: one for each remainder of a key read off their lengths. */
    private static final int KEPT = 32;

    private final String body;

    private final List<Parameter> parameters;

    private final List<String> names;

    private final boolean query;

    private final boolean block;

    /** The expression a call evaluates: the body itself, or the one value its query selects; null for a block. */
    private final String expression;

    private final boolean queryless;

    /** Whether the body may be read over its arguments as over a row's columns (see {@link SqlBodyOverColumns}). */
    private final boolean overColumns;

    private final AtomicReferenceArray<SqlBodyTemplate> templates = new AtomicReferenceArray<SqlBodyTemplate>(KEPT);

    /** The keys last met without a template, so that arguments written once each make none. */
    private final int[] missed = new int[KEPT];

    private SqlBodyPlan(final Function function, final String body, final QueryExecutor queryExecutor,
                        final FunctionRegistry functions) {
        this.body = body;
        this.parameters = function.getParameters();
        this.names = new ArrayList<String>();
        for (final Parameter parameter : parameters) {
            names.add(parameter.getName());
        }
        this.query = queryExecutor.isQueryStatement(body);
        this.block = !query && queryExecutor.isProceduralBlock(body);
        if (!query && !block) {
            // A body that opens a block and does not parse as one is refused with its own syntax error.
            queryExecutor.reportBlockSyntaxError(body);
        }
        this.expression = query ? BareValueBodies.valueOf(body, functions) : block ? null : body;
        this.queryless = expression != null && ShapedExpressionParser.isShareable(expression);
        this.overColumns = queryless && !names.isEmpty() && isPlainOver(expression, parameters, names);
    }

    /**
     * Whether the body is written of what {@link SqlBodyValue} tells of, over parameters of plain names: one written
     * in quotes, or named as a function that is called without parentheses is, has its argument written out.
     */
    private static boolean isPlainOver(final String expression, final List<Parameter> parameters,
                                       final List<String> names) {
        final List<SqlBodyValue> values = new ArrayList<SqlBodyValue>();
        for (int i = 0; i < names.size(); i++) {
            final String name = names.get(i);
            final DataType type = parameters.get(i).getDataType();
            for (int c = 0; c < name.length(); c++) {
                final char letter = name.charAt(c);
                if (!(letter >= 'A' && letter <= 'Z' || letter == '_' || c > 0 && letter >= '0' && letter <= '9')) {
                    return false;
                }
            }
            if (names.indexOf(name) != i || name.startsWith("CURRENT_") || name.startsWith("LOCALTIME")) {
                return false;
            }
            values.add(SqlBodyOverColumns.isText(type) ? SqlBodyValue.TEXT
                : type instanceof BooleanType ? SqlBodyValue.BOOLEAN
                : SqlBodyValue.isPlainNumber(type) ? SqlBodyValue.number(SqlBodyValue.ARGUMENT_DIGITS,
                    ((NumericType) type).getScale()) : null);
        }
        try {
            return SqlBodyValue.of(ExpressionEvaluator.parse(expression), names, values) != null;
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * The plan of a function's body.
     *
     * @param function      the function
     * @param queryExecutor reads what the body is
     * @param functions     the functions, which tell an aggregate from a value's function
     * @return the plan, or null for a body that says nothing
     */
    static SqlBodyPlan of(final Function function, final QueryExecutor queryExecutor,
                          final FunctionRegistry functions) {
        final Object kept = function.getBodyPlan();
        if (kept != null) {
            return (SqlBodyPlan) kept;
        }
        // A body that closes its own frame before a semicolon runs what the frame holds (see SqlUdfBodyFrame).
        final String body = SqlUdfBodyFrame.executableBody(function.getBody());
        if (body == null || body.isEmpty()) {
            return null;
        }
        final SqlBodyPlan plan = new SqlBodyPlan(function, body.trim(), queryExecutor, functions);
        function.setBodyPlan(plan);
        return plan;
    }

    /** The text a call runs. */
    String body() {
        return body;
    }

    /** The function's parameters. */
    List<Parameter> parameters() {
        return parameters;
    }

    /** The parameters' names. */
    List<String> names() {
        return names;
    }

    /** Whether the body may be read over its arguments as over a row's columns (see {@link SqlBodyOverColumns}). */
    boolean readsOverColumns() {
        return overColumns;
    }

    /** Whether the body is a query. */
    boolean isQuery() {
        return query;
    }

    /** Whether the body is a scripting block. */
    boolean isBlock() {
        return block;
    }

    /** The expression that answers a call, or null for a block and for a query that reads rows. */
    String expression() {
        return expression;
    }

    /** Whether the body is an expression that holds no query of its own. */
    boolean readsNoQuery() {
        return queryless;
    }

    /**
     * The body's query over the arguments.
     *
     * @param arguments each argument as SQL text
     * @return the bound query
     */
    String queryOver(final List<String> arguments) {
        return ParameterReferences.bound(body, names.subList(0, arguments.size()), arguments);
    }

    /**
     * The body's expression over the arguments, as a parse of the text they are written into builds it.
     *
     * @param arguments each argument as SQL text
     * @return the expression
     */
    Expression expressionOver(final List<String> arguments) {
        final ArgumentLiteral[] written = literalsOf(arguments);
        if (written == null) {
            return ExpressionEvaluator.parseShaped(
                ParameterReferences.bound(expression, names.subList(0, arguments.size()), arguments));
        }
        int key = 0;
        for (final ArgumentLiteral argument : written) {
            key = key * 131 + argument.lengthKey();
        }
        final int place = (key ^ key >>> 16) & KEPT - 1;
        final SqlBodyTemplate template = templates.get(place);
        if (template != null && template.isWrittenAs(written)) {
            final Expression over = template.expressionOver(written);
            if (over != null) {
                return over;
            }
        }
        final List<int[]> replaced = new ArrayList<int[]>();
        final String text = ParameterReferences.bound(expression, names.subList(0, arguments.size()), arguments,
            replaced);
        final Expression parsed = ExpressionEvaluator.parseShaped(text);
        if (missed[place] != key) {
            missed[place] = key;
        } else if (template == null || !template.isWrittenAs(written)) {
            templates.set(place, SqlBodyTemplate.of(text, replaced, written, parsed));
        }
        return parsed;
    }

    /** The arguments' literals, or null where one is not told apart. */
    private static ArgumentLiteral[] literalsOf(final List<String> arguments) {
        final ArgumentLiteral[] written = new ArgumentLiteral[arguments.size()];
        for (int i = 0; i < written.length; i++) {
            written[i] = ArgumentLiteral.of(arguments.get(i));
            if (written[i] == null) {
                return null;
            }
        }
        return written;
    }
}
