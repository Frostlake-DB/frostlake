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

package dev.frostlake.types;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A constant FLOAT becomes a DECFLOAT at its exact binary value, through a relation without a FROM and a set operation
 * too; a VARIANT holding a FLOAT does not become one.
 */
public class VariantFloatToDecfloatTest extends MeasuredCellsTestSupport {

    @Test
    public void exactValues() {
        assertCells(new String[][] {
            {"SELECT x::DECFLOAT = '0.10000000000000000555111512312578270212'::DECFLOAT FROM "
                + "(SELECT 0.1::FLOAT x)",
                "true"},
            {"SELECT COUNT(*) FROM (SELECT 0.1::FLOAT AS d UNION ALL SELECT 1::DECFLOAT) WHERE d "
                + "= '0.10000000000000000555111512312578270212'::DECFLOAT",
                "1"},
        });
    }

    @Test
    public void aVariant() {
        assertCells(new String[][] {
            {"SELECT TO_VARIANT(0.1::FLOAT)::DECFLOAT",
                "REFUSED DecFloat not supported"},
            {"SELECT TO_VARIANT(-1.5::DECFLOAT)::VARCHAR, (-1.5::DECFLOAT)::VARCHAR, "
                + "TO_VARCHAR(-1e-10::DECFLOAT)",
                "-1.5|-1.5|-0.0000000001"},
        });
    }
}
