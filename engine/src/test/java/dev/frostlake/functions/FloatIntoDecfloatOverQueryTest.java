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
 * A FLOAT constant read out of a select with no FROM is exact in a DECFLOAT, as the constant itself is, and TRY_CAST
 * takes no FLOAT into a DECFLOAT.
 */
public class FloatIntoDecfloatOverQueryTest extends MeasuredCellsTestSupport {

    @Test
    public void aConstantIsReadThroughTheSelect() {
        assertCells(new String[][] {
            {"SELECT x::DECFLOAT::VARCHAR FROM (SELECT 0.1::FLOAT AS x)", "1.0000000000000000555111512312578270212e-1"},
            {"WITH c AS (SELECT 0.1::FLOAT AS x) SELECT x::DECFLOAT::VARCHAR FROM c",
                "1.0000000000000000555111512312578270212e-1"},
        });
    }

    @Test
    public void tryCastRefusesTheSource() {
        assertCells(new String[][] {
            {"SELECT TRY_CAST(0.1::FLOAT AS DECFLOAT) AS a",
                "REFUSED SQL compilation error: | Function TRY_CAST cannot be used with arguments of "
                    + "types FLOAT and DECFLOAT(38)"},
            {"SELECT TRY_TO_DECFLOAT(x) FROM (SELECT 0.1::FLOAT AS x)",
                "REFUSED SQL compilation error: | Function TRY_CAST cannot be used with arguments of "
                    + "types FLOAT and DECFLOAT(38)"},
        });
    }
}
