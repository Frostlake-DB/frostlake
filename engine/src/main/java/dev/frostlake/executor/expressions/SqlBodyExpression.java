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

/** A SQL function's body as an expression over the arguments of one call. */
final class SqlBodyExpression {

    private final ArgumentLiteral[] arguments;

    private final Expression expression;

    /**
     * @param arguments  the arguments written into the body
     * @param expression the body over them
     */
    SqlBodyExpression(final ArgumentLiteral[] arguments, final Expression expression) {
        this.arguments = arguments;
        this.expression = expression;
    }

    /** Whether a call's arguments are these, character by character. */
    boolean isOver(final ArgumentLiteral[] others) {
        for (int i = 0; i < arguments.length; i++) {
            if (!arguments[i].text().equals(others[i].text())) {
                return false;
            }
        }
        return true;
    }

    /** The body over the arguments. */
    Expression expression() {
        return expression;
    }
}
