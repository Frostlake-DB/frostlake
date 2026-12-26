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

package dev.frostlake.functions.aggregate;

import dev.frostlake.functions.AggregateFunction;
import dev.frostlake.functions.ArrayArgumentKind;
import dev.frostlake.types.ArrayType;

import java.util.List;

/**
 * ARRAY_UNION_AGG(array) — an aggregate whose every input row is itself an ARRAY. The result is the union
 * of all those arrays with duplicate elements removed, preserving first-seen order. NULL inputs contribute
 * nothing, and an argument typed as anything but an array - a number, a text, a BOOLEAN, a date, an OBJECT - is
 * refused as the statement compiles: "Invalid argument types for function 'ARRAY_UNION_AGG': (NUMBER(1,0))".
 */
public class ArrayUnionAgg extends AggregateFunction {
    public ArrayUnionAgg() {
        super("ARRAY_UNION_AGG", ArrayType.ARRAY);
    }

    @Override
    public Accumulator createAccumulator() {
        return new ArrayUnionAggAccumulator();
    }

    @Override
    public Object evaluate(final List<Object> args) { return null; }

    /** The one argument is an array and nothing else. */
    @Override
    public ArrayArgumentKind arrayArgumentKind(final int position) {
        return position == 0 ? ArrayArgumentKind.ARRAY : null;
    }

    @Override
    public int getMinArgCount() { return 1; }
    @Override
    public int getMaxArgCount() { return 1; }
}
