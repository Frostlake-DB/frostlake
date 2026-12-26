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

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Judges a task's WHEN condition as the statement that sets it does: the condition is evaluated without a
 * warehouse, so it is built only of comparisons, Boolean operators, conversions between types and the four
 * functions that read a stream's or a task run's state. Arithmetic, a concatenation, a list of values to be IN and
 * every other function are refused when the task is created or its condition modified, whatever the condition would
 * answer.
 *
 * <p>It subclasses the printer for its traversal only; the printed string is discarded.
 */
public final class TaskConditionWalk extends AstPrinterVisitor {

    private static final List<String> ALLOWED = Arrays.asList("SYSTEM$GET_PREDECESSOR_RETURN_VALUE",
        "SYSTEM$PREDECESSORS_STATE", "SYSTEM$STREAM_HAS_DATA", "SYSTEM$TASK_COMPLETION_STATE");

    private static final String REFUSAL = "Invalid expression for task condition expression. Only some data type "
        + "conversions and the following functions are allowed: [" + String.join(", ", ALLOWED)
        + "]. Please see the documentation for more details.";

    private TaskConditionWalk() {
    }

    /**
     * Refuses a condition a task may not carry.
     *
     * @param condition the condition's text, as written after WHEN
     */
    public static void require(final String condition) {
        ExpressionEvaluator.parse(condition).accept(new TaskConditionWalk());
    }

    @Override
    public String visitBinaryOperation(final BinaryOperationExpression expr) {
        switch (expr.getOperator()) {
            case ADD:
            case SUBTRACT:
            case MULTIPLY:
            case DIVIDE:
            case MODULO:
            case CONCAT:
                throw new RuntimeException(REFUSAL);
            default:
                return super.visitBinaryOperation(expr);
        }
    }

    @Override
    public String visitIn(final InExpression expr) {
        if (!expr.hasSubquery()) {
            throw new RuntimeException(REFUSAL);
        }
        return super.visitIn(expr);
    }

    @Override
    public String visitFunctionCall(final FunctionCallExpression expr) {
        final String name = expr.getFunctionName() == null ? "" : expr.getFunctionName().toUpperCase(Locale.ROOT);
        if (!ALLOWED.contains(name) && !converts(name)) {
            throw new RuntimeException(REFUSAL);
        }
        return super.visitFunctionCall(expr);
    }

    /** Whether a function's name is one of the conversion family's, which is left to the call itself. */
    private static boolean converts(final String name) {
        return "CAST".equals(name) || "TRY_CAST".equals(name) || name.startsWith("TO_")
            || name.startsWith("TRY_TO_");
    }
}
