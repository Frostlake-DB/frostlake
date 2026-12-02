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
 * ARRAY_CONTAINS and ARRAY_POSITION over a structured ARRAY look for a value of the array's element family: any
 * number in a numeric array, which finds only a member of its own family's value - a DECFLOAT a DECFLOAT member of
 * any spelling, a NUMBER no DECFLOAT member - and otherwise the element's own type; anything else, a VARIANT
 * included, is refused as an invalid type at position 1, placed nowhere. Every answer is live-verified.
 */
public class ArrayContainsStructuredNeedleTest extends MeasuredCellsTestSupport {

    private static String invalid(final String type, final String function) {
        return "REFUSED SQL compilation error: | Invalid type [" + type + "] for function '" + function
            + "' at position 1";
    }

    @Test
    public void aDecfloatFindsADecfloatMember() {
        assertCells(new String[][] {
            {"SELECT ARRAY_CONTAINS(1.5::DECFLOAT, ['1.5']::ARRAY(DECFLOAT))", "true"},
            {"SELECT ARRAY_CONTAINS(1.50::DECFLOAT, ['1.5']::ARRAY(DECFLOAT))", "true"},
            {"SELECT ARRAY_CONTAINS(2::DECFLOAT, ['1.5', '2']::ARRAY(DECFLOAT))", "true"},
            {"SELECT ARRAY_CONTAINS(1.5::DECFLOAT, [1.5::DECFLOAT])", "true"},
            {"SELECT ARRAY_POSITION(1.5::DECFLOAT, ['1.5']::ARRAY(DECFLOAT))", "0"},
            {"SELECT ARRAY_CONTAINS(1.5, ['1.5']::ARRAY(DECFLOAT))", "false"},
            {"SELECT ARRAY_CONTAINS(1.5::FLOAT, ['1.5']::ARRAY(DECFLOAT))", "false"},
            {"SELECT ARRAY_CONTAINS(1.5::DECFLOAT, [1.5])", "false"},
            {"SELECT ARRAY_CONTAINS(1.5::DECFLOAT, ['1.5'])", "false"},
            {"SELECT ARRAY_CONTAINS(NULL::DECFLOAT, ['1.5']::ARRAY(DECFLOAT))", "null"},
        });
    }

    @Test
    public void aValueOfAnotherFamilyIsRefused() {
        assertCells(new String[][] {
            {"SELECT ARRAY_CONTAINS(1::VARIANT, [1]::ARRAY(NUMBER))", invalid("VARIANT", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_POSITION(1::VARIANT, [1]::ARRAY(NUMBER))", invalid("VARIANT", "ARRAY_POSITION")},
            {"SELECT ARRAY_CONTAINS('1.5'::VARIANT, ['1.5']::ARRAY(DECFLOAT))", invalid("VARIANT", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS('1', [1]::ARRAY(NUMBER))", invalid("VARCHAR(1)", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS(1, ['a']::ARRAY(VARCHAR))", invalid("NUMBER(1,0)", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS(TRUE, [1]::ARRAY(NUMBER))", invalid("BOOLEAN", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS(CURRENT_DATE, ['a']::ARRAY(VARCHAR))", invalid("DATE", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS('2024-01-01', ['2024-01-01']::ARRAY(DATE))", invalid("VARCHAR(10)",
                "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS([1], [[1]]::ARRAY(ARRAY(NUMBER)))", invalid("ARRAY", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS(1, [1]::ARRAY(VARIANT))", invalid("NUMBER(1,0)", "ARRAY_CONTAINS")},
            {"SELECT ARRAY_CONTAINS(1::VARIANT, [1])", "true"},
            {"SELECT ARRAY_CONTAINS(1, [1]::ARRAY(NUMBER))", "true"},
            {"SELECT ARRAY_CONTAINS(1.5::FLOAT, [1]::ARRAY(NUMBER))", "false"},
            {"SELECT ARRAY_CONTAINS(1, [1.5]::ARRAY(FLOAT))", "false"},
            {"SELECT ARRAY_CONTAINS('2024-01-01'::DATE, ['2024-01-01']::ARRAY(DATE))", "true"},
            {"SELECT ARRAY_CONTAINS(TRUE, [TRUE]::ARRAY(BOOLEAN))", "true"},
        });
    }
}
