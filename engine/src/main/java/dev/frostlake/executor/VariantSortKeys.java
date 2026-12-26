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

import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.functions.scalar.ArrayFunctionHelper;
import dev.frostlake.types.VariantType;
import dev.frostlake.values.VariantValue;

/**
 * A sort key of a VARIANT, as the sort compares it. A VARIANT's member reaches a row carried as whatever it is -
 * a text, a flag, a number, a date - and two such members compared as plain values sort by their text; the
 * account sorts a VARIANT key in the VARIANT order, BOOLEAN before NUMBER before the timestamps, TIME, DATE,
 * STRING, BINARY, OBJECT, ARRAY and JSON null (live-verified). A key whose declared type is VARIANT is therefore
 * compared as the VARIANT it is.
 */
final class VariantSortKeys {

    private VariantSortKeys() {
    }

    /** Whether a key's declared type is VARIANT; a key that cannot be typed is not taken for one. */
    static boolean isVariant(final ExpressionEvaluator evaluator, final String key) {
        try {
            return evaluator.inferStaticType(ExpressionEvaluator.parse(key)) instanceof VariantType;
        } catch (final RuntimeException untyped) {
            return false;
        }
    }

    /** Whether a parsed key's declared type is VARIANT; a key that cannot be typed is not taken for one. */
    static boolean isVariant(final ExpressionEvaluator evaluator, final Expression key) {
        try {
            return evaluator.inferStaticType(key) instanceof VariantType;
        } catch (final RuntimeException untyped) {
            return false;
        }
    }

    /**
     * A VARIANT key's value as the VARIANT it is.
     *
     * @param value the key's value on a row, or null
     * @return the value as a VARIANT, null for SQL NULL
     */
    static Object of(final Object value) {
        if (value == null || value instanceof VariantValue) {
            return value;
        }
        return VariantValue.ofNode(ArrayFunctionHelper.toNode(ArrayFunctionHelper.MAPPER, value));
    }
}
