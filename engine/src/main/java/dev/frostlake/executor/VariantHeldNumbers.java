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

import dev.frostlake.functions.scalar.SharedFunctionHelpers;
import dev.frostlake.values.BinaryValue;

/**
 * A VARIANT's member that converts to no number, met where a number is read: a date, a time, a timestamp or a
 * binary value. A value of one of those types is refused by its type as the statement compiles, so one that
 * arrives where a number is read is held by a VARIANT, and the account refuses it as the cast it fails:
 * {@code Failed to cast variant value "2020-01-01" to REAL} (live-verified).
 */
public final class VariantHeldNumbers {

    private VariantHeldNumbers() {
    }

    /** Whether a value is one a VARIANT holds that converts to no number. */
    public static boolean isNoNumber(final Object value) {
        return value instanceof BinaryValue || SharedFunctionHelpers.isNativeTemporal(value);
    }

    /**
     * Refuses such a value where a number is read from it.
     *
     * @param value  the value read, which may be any
     * @param target the number it would be read as, REAL or FIXED
     * @throws NumericConversionException where the value is a date, a time, a timestamp or a binary value
     */
    public static void requireNumber(final Object value, final String target) {
        if (value instanceof BinaryValue) {
            throw refusal(((BinaryValue) value).toHex(), target);
        }
        if (SharedFunctionHelpers.isNativeTemporal(value)) {
            throw refusal(SharedFunctionHelpers.variantTemporalText(SharedFunctionHelpers.inSessionZone(value)),
                target);
        }
    }

    private static NumericConversionException refusal(final String text, final String target) {
        return new NumericConversionException("Failed to cast variant value \"" + text + "\" to " + target);
    }
}
