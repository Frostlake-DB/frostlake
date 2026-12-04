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

package dev.frostlake.functions.scalar.math;

import dev.frostlake.functions.NumericArgumentFunction;
import dev.frostlake.functions.scalar.SharedFunctionHelpers;
import dev.frostlake.functions.scalar.WholeNumberArgument;
import dev.frostlake.types.DecimalText;
import dev.frostlake.types.NumericType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * SCALED_ROUND_INT_DIVIDE(x, y [, z]) divides x by y as the {@code /} operator divides two exact numbers: the
 * quotient carries the dividend's scale plus six, at most twelve unless the dividend's own scale is larger, and is
 * rounded half away from zero - {@code SCALED_ROUND_INT_DIVIDE(7, 3)} is 2.333333, {@code (-1, 2000000)} is -0.000001.
 *
 * <p>The division is always exact: a FLOAT, a VARIANT or a DECFLOAT operand is first converted to a whole
 * NUMBER(18,0), rounded half away from zero, so {@code SCALED_ROUND_INT_DIVIDE(7.5::FLOAT, 1)} is 8.000000 and a
 * VARIANT 7.4 divides as 7; a text reads as the number it spells, as it does beside {@code /}. A zero divisor is
 * {@code Division by zero} and a NULL operand is NULL. The optional third argument is not used, though a type no
 * number converts from (a BOOLEAN, a DATE, a BINARY) is refused there as in the other two.
 */
public class ScaledRoundIntDivide extends NumericArgumentFunction {

    /** The function's name. */
    public static final String NAME = "SCALED_ROUND_INT_DIVIDE";

    public ScaledRoundIntDivide() {
        super(NAME, NumericType.NUMBER);
    }

    @Override
    public Object evaluate(final List<Object> args) {
        final Object dividendArg = args.get(0);
        final Object divisorArg = args.get(1);
        if (dividendArg == null || divisorArg == null) {
            return null;
        }
        final BigDecimal divisor = exact(divisorArg);
        if (divisor.signum() == 0) {
            throw new RuntimeException("Division by zero");
        }
        return SharedFunctionHelpers.divideWithSnowflakeScale(exact(dividendArg), divisor);
    }

    /**
     * An operand as the exact number the division takes: a FLOAT rounded half away from zero to the whole
     * NUMBER(18,0) it converts to, and refused where that type cannot hold it; any other number as it is.
     */
    private static BigDecimal exact(final Object operand) {
        if (operand instanceof Double || operand instanceof Float) {
            WholeNumberArgument.requireFittingFloat(operand, WholeNumberArgument.WIDE, false);
            return BigDecimal.valueOf(((Number) operand).doubleValue()).setScale(0, RoundingMode.HALF_UP);
        }
        return DecimalText.parse(operand.toString());
    }

    /** The third argument is not read, so a text there is never converted: (7, 3, 'x') is 2.333333. */
    @Override
    public boolean readsNumberAt(final int position) {
        return position < 2;
    }

    @Override
    public int getMinArgCount() {
        return 2;
    }

    @Override
    public int getMaxArgCount() {
        return 3;
    }
}
