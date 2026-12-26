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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.expressions.ArrayAccessExpression;
import dev.frostlake.executor.expressions.AstPrinterVisitor;
import dev.frostlake.executor.expressions.FunctionCallExpression;
import dev.frostlake.executor.expressions.ObjectAccessExpression;

/**
 * Whether an expression reads a field or an element of a semi-structured value: by a path, an index or a call of
 * GET, each of which is GET to the account.
 */
final class FieldReadWalk extends AstPrinterVisitor {

    private boolean found;

    /** Whether the expression walked reads one. */
    boolean found() {
        return found;
    }

    @Override
    public String visitObjectAccess(final ObjectAccessExpression expr) {
        found = true;
        return super.visitObjectAccess(expr);
    }

    @Override
    public String visitArrayAccess(final ArrayAccessExpression expr) {
        found = true;
        return super.visitArrayAccess(expr);
    }

    @Override
    public String visitFunctionCall(final FunctionCallExpression expr) {
        found = found || "GET".equalsIgnoreCase(expr.getFunctionName());
        return super.visitFunctionCall(expr);
    }
}
