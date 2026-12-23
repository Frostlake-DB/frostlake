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

import dev.frostlake.executor.expressions.AstPrinterVisitor;
import dev.frostlake.executor.expressions.ExecuteImmediateExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.executor.expressions.SubqueryExpression;
import dev.frostlake.executor.expressions.SystemStreamHasDataExpression;
import dev.frostlake.executor.expressions.SystemUserTaskCancelExpression;
import dev.frostlake.executor.expressions.WindowFunctionExpression;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.security.SessionSettings;

import java.util.Set;

/**
 * Whether a block's own expression that reads a query may read without holding the engine's data, as a query the
 * block runs as a statement does: it is judged by the same rules, over every name and call the expression holds,
 * its subqueries' among them.
 */
final class BlockExpressionReads {

    private BlockExpressionReads() {
    }

    private static final String WAIT = "SYSTEM$WAIT";

    /** Where the built-in functions that work on their arguments alone live. */
    private static final String SCALARS = "dev.frostlake.functions.scalar.";

    /** The families of them: none reads a table, a stream, or anything else of the engine. */
    private static final Set<String> VALUE_FAMILIES = Set.of("string", "math", "datetime", "conditional",
        "conversion", "semistructured", "hash", "encoding");

    /**
     * Whether an expression works on the values it is given and nothing else: operators, conversions, and built-in
     * functions of the families that reach nothing of the engine. A block that runs beside other sessions works
     * such an expression out between two statements holding none of the engine's data; any other one holds the data
     * still while it is evaluated, as a query does.
     *
     * @param expression the expression
     * @param registry   the engine's functions
     * @return true when nothing the expression holds may read the engine's data or state
     */
    static boolean worksOnValues(final Expression expression, final FunctionRegistry registry) {
        final boolean[] reaches = {false};
        try {
            expression.accept(new AstPrinterVisitor() {
                @Override
                public String visitFunctionCall(final FunctionCallExpression expr) {
                    if (!ofValueFamily(expr, registry)) {
                        reaches[0] = true;
                    }
                    return super.visitFunctionCall(expr);
                }

                @Override
                public String visitSubquery(final SubqueryExpression expr) {
                    reaches[0] = true;
                    return "";
                }

                @Override
                public String visitExecuteImmediate(final ExecuteImmediateExpression expr) {
                    reaches[0] = true;
                    return "";
                }

                @Override
                public String visitSystemStreamHasData(final SystemStreamHasDataExpression expr) {
                    reaches[0] = true;
                    return "";
                }

                @Override
                public String visitSystemUserTaskCancel(final SystemUserTaskCancelExpression expr) {
                    reaches[0] = true;
                    return "";
                }

                @Override
                public String visitWindowFunction(final WindowFunctionExpression expr) {
                    reaches[0] = true;
                    return "";
                }
            });
        } catch (final RuntimeException unreadable) {
            return false;
        }
        return !reaches[0];
    }

    /**
     * Whether an expression calls SYSTEM$WAIT itself, outside any query it reads: a block that runs beside other
     * sessions evaluates such an expression holding the engine alone, which the wait gives up, where one that
     * shared the engine would keep it for the wait.
     *
     * @param expression the expression
     * @return true when a wait of the expression gives the engine up
     */
    static boolean waits(final Expression expression) {
        final boolean[] waits = {false};
        try {
            expression.accept(new AstPrinterVisitor() {
                @Override
                public String visitFunctionCall(final FunctionCallExpression expr) {
                    if (WAIT.equalsIgnoreCase(expr.getFunctionName())) {
                        waits[0] = true;
                    }
                    return super.visitFunctionCall(expr);
                }

                @Override
                public String visitSubquery(final SubqueryExpression expr) {
                    return "";
                }
            });
        } catch (final RuntimeException unreadable) {
            return false;
        }
        return waits[0];
    }

    /** Whether a call names, bare, a built-in function of a family that works on its arguments alone. */
    private static boolean ofValueFamily(final FunctionCallExpression call, final FunctionRegistry registry) {
        if (registry == null || call.getNameExpression() != null || call.getFunctionName() == null
                || call.getNameParts() != null && call.getNameParts().size() > 1) {
            return false;
        }
        final BuiltInFunction function = registry.getFunction(call.getFunctionName());
        if (function == null) {
            return false;
        }
        final String name = function.getClass().getName();
        if (!name.startsWith(SCALARS)) {
            return false;
        }
        final int end = name.indexOf('.', SCALARS.length());
        return end > 0 && VALUE_FAMILIES.contains(name.substring(SCALARS.length(), end));
    }

    /** What stands for an expression whose own text keeps it holding the data, whatever the catalog holds. */
    static final String HOLDS = "";

    /**
     * The text an expression is judged by, which is the same for as long as the expression is.
     *
     * @param expression the expression, which holds a subquery
     * @return every name and call of it, or {@link #HOLDS} for one that reads more than rows by what it is written as
     */
    static String judgedText(final Expression expression) {
        try {
            final String text = AstPrinterVisitor.print(expression);
            return ReadOnlyRequest.tokenRefusal(text) == null && ParallelReadRequest.readsRowsOnly(text)
                ? text : HOLDS;
        } catch (final RuntimeException unreadable) {
            return HOLDS;
        }
    }

    /**
     * Whether an expression reaches nothing but tables' rows. One that cannot be judged holds the data.
     *
     * @param text     what {@link #judgedText} answered for the expression
     * @param executor the executor running the block
     * @return true when it may read without holding the data
     */
    static boolean beside(final String text, final QueryExecutor executor) {
        try {
            if (HOLDS.equals(text) || executor.getTransactionManager().inAtomicSection()) {
                return false;
            }
            final Catalog catalog = executor.getCatalog();
            final SessionSettings session = executor.boundSessionSettings();
            return !ReadOnlyBodies.reachWrite(catalog, text, session)
                && ParallelReadRequest.reachesRowsOnly(catalog, text, session, catalog.getCurrentDatabase(),
                    catalog.getCurrentSchema());
        } catch (final RuntimeException unreadable) {
            return false;
        }
    }
}
