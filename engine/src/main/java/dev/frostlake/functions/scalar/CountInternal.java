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
package dev.frostlake.functions.scalar;

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.types.NumericType;

import java.util.List;

/**
 * COUNT_INTERNAL — a name the account knows, which its planner gives COUNT, and which a query may not use. A call
 * of fewer than two arguments is refused by the count, {@code COUNT_INTERNAL(1)} being "not enough arguments for
 * function [COUNT_INTERNAL(1)], expected 2, got 1" (live-verified); a call of two or more is refused as a call of
 * an unknown function, and answers NULL for a NULL argument as every scalar function does.
 */
public class CountInternal extends BuiltInFunction {

    /** The function's name. */
    public static final String NAME = "COUNT_INTERNAL";

    public CountInternal() {
        super(NAME, new NumericType("NUMBER", 18, 0));
    }

    @Override
    public Object evaluate(final List<Object> args) {
        for (final Object arg : args) {
            if (arg == null) {
                return null;
            }
        }
        throw new RuntimeException(SqlCompilationError.of("Unknown function " + NAME + "."));
    }

    @Override
    public int getMinArgCount() {
        return 2;
    }

    @Override
    public int getMaxArgCount() {
        return Integer.MAX_VALUE;
    }
}
