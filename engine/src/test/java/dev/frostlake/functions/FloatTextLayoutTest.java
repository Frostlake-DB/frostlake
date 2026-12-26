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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A FLOAT as text: a sign written before a space stands at the digits of TME, a model refused for a FLOAT names REAL,
 * and a subnormal prints ten digits of its exact value.
 */
public class FloatTextLayoutTest extends MeasuredCellsTestSupport {

    @Test
    public void layout() {
        assertCells(new String[][] {
            {"SELECT TO_VARCHAR(SQRT(2), 'S TME')", " +1.414213562373095E0"},
            {"SELECT TO_VARCHAR(-SQRT(2), 'STME')", "-1.414213562373095E0"},
            {"SELECT TO_VARCHAR(-SQRT(2), 'S TME')", " -1.414213562373095E0", ENGINE_ONLY},
            {"SELECT TO_VARCHAR(-(0::FLOAT), 'te')",
                "REFUSED Bad output format model 'te' for REAL: invalid numeric format keyword: 'te'"},
            {"SELECT TO_VARCHAR(1, 'te')",
                "REFUSED Bad output format model 'te' for FIXED: invalid numeric format keyword: 'te'"},
            {"SELECT TO_VARCHAR(5e-324::FLOAT)", "4.940656458e-324"},
        });
    }
}
