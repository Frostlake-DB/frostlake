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

import dev.frostlake.types.DataType;

/**
 * A call of a user-defined function written in JavaScript, Java or Python as a plan writes it: the function's name and
 * its parameters, each with its type, {@code FN(X FLOAT)}, in place of the arguments (live-verified), and the type it
 * answers.
 */
final class ExternalFunctionCall {

    private final String text;
    private final DataType returnType;
    private final String handler;

    /**
     * @param text       the call as the plan writes it
     * @param returnType the type the function answers, or null where it is not known
     * @param handler    the function's name where an operator of the plan's own computes it, or null
     */
    ExternalFunctionCall(final String text, final DataType returnType, final String handler) {
        this.text = text;
        this.returnType = returnType;
        this.handler = handler;
    }

    String getText() {
        return text;
    }

    /** The name the plan's ExtensionFunction operator lists for the function, or null where it lists none. */
    String getHandler() {
        return handler;
    }

    DataType getReturnType() {
        return returnType;
    }
}
