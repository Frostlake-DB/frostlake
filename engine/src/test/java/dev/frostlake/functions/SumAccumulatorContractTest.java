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

package dev.frostlake.functions;

import dev.frostlake.functions.aggregate.Sum;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * SUM's {@link AggregateFunction.Accumulator} contract. The grouped and windowed fast paths compute
 * SUM directly, so the accumulator is exercised only through this API — accumulate/getResult and
 * the Snowflake rule that SUM over no non-null inputs is NULL, not zero.
 */
public class SumAccumulatorContractTest {

    @Test
    public void accumulateSkipsNullsAndSums() {
        final AggregateFunction.Accumulator acc = new Sum().createAccumulator();
        assertNull(acc.getResult(), "no inputs yet: SUM is NULL");

        acc.accumulate(1);
        acc.accumulate(null);
        acc.accumulate(new BigDecimal("2.5"));
        assertEquals(0, new BigDecimal("3.5").compareTo((BigDecimal) acc.getResult()));
    }
}
