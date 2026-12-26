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

package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * ARRAY_DISTINCT, ARRAY_INTERSECTION and ARRAY_EXCEPT match elements the way VARIANT {@code =} compares them: a
 * DOUBLE beside an exact number as a double, so an integer and the double it converts to are one element, while
 * two exact numbers stay apart however close. An element is a duplicate of ANY earlier one it matches;
 * ARRAY_INTERSECTION walks the longer array (array2 when the two are as long) and keeps that array's elements in
 * its order; ARRAY_EXCEPT removes, per element of array2, the earliest element of array1 it matches
 * (live-verified).
 */
public class ArrayFunctionDoubleMatchTest extends MeasuredCellsTestSupport {

    @Test
    public void distinctMergesAnIntegerAndTheDoubleItConvertsTo() {
        assertCells(new String[][] {
            {"SELECT ARRAY_SIZE(ARRAY_DISTINCT([12345678901234567890, 1.2345678901234567e19::DOUBLE]))", "1"},
            {"SELECT ARRAY_SIZE(ARRAY_DISTINCT([12345678901234567890, 1.2345678901234567e19]))", "2"},
            {"SELECT ARRAY_DISTINCT([12345678901234567890, 12345678901234567890::DOUBLE])",
                "[12345678901234567890]"},
            {"SELECT ARRAY_DISTINCT([9007199254740993, 9007199254740993::DOUBLE])", "[9007199254740993]"},
            {"SELECT ARRAY_DISTINCT([9007199254740993, 9007199254740992])",
                "[9007199254740993,9007199254740992]"},
            {"SELECT ARRAY_DISTINCT([9007199254740993, 9007199254740992, 9007199254740993::DOUBLE])",
                "[9007199254740993,9007199254740992]"},
            {"SELECT ARRAY_DISTINCT([9007199254740993::DOUBLE, 9007199254740993, 9007199254740992])",
                "[9.007199254740992e+15]"},
            {"SELECT ARRAY_DISTINCT([9007199254740992, 9007199254740993::DOUBLE, 9007199254740993])",
                "[9007199254740992]"},
            {"SELECT ARRAY_DISTINCT([1, 2, 1::DOUBLE, 2])", "[1,2]"},
            {"SELECT ARRAY_DISTINCT([0::DOUBLE, -0::DOUBLE, '-0'::DOUBLE, 0])", "[0.000000000000000e+00]"},
            {"SELECT ARRAY_DISTINCT([0.3, 0.1::DOUBLE + 0.2::DOUBLE])", "[0.3,3.000000000000000e-01]"},
            {"SELECT ARRAY_DISTINCT([123456789012345.67, 123456789012345.67::DOUBLE])", "[123456789012345.67]"},
            {"SELECT ARRAY_DISTINCT([[1], [1::DOUBLE]])", "[[1]]"},
            {"SELECT ARRAY_DISTINCT([OBJECT_CONSTRUCT('a', 1, 'b', 2), PARSE_JSON('{\"b\":2,\"a\":1}')])",
                "[{\"a\":1,\"b\":2}]"},
            {"SELECT ARRAY_DISTINCT(['1', 1::DOUBLE])", "[\"1\",1.000000000000000e+00]"},
            {"SELECT ARRAY_DISTINCT(PARSE_JSON('[1, 1.0, 1e0, 10e-1]'))", "[1]"},
        });
    }

    @Test
    public void intersectionWalksTheLongerArray() {
        assertCells(new String[][] {
            {"SELECT ARRAY_INTERSECTION([12345678901234567890], [12345678901234567890::DOUBLE])",
                "[1.234567890123457e+19]"},
            {"SELECT ARRAY_INTERSECTION([12345678901234567890], [1.2345678901234567e19])", "[]"},
            {"SELECT ARRAY_INTERSECTION([1, 2], [2, 1])", "[2,1]"},
            {"SELECT ARRAY_INTERSECTION([1, 2, 3], [3, 2])", "[2,3]"},
            {"SELECT ARRAY_INTERSECTION([3, 2], [1, 2, 3])", "[2,3]"},
            {"SELECT ARRAY_INTERSECTION([1, 2, 2], [2, 1, 2])", "[2,1,2]"},
            {"SELECT ARRAY_INTERSECTION([1, 1, 2, 5], [2, 1, 3])", "[1,2]"},
            {"SELECT r, TYPEOF(r[0]) FROM (SELECT ARRAY_INTERSECTION([2, 2::DOUBLE], [2::DOUBLE]) r)", "[2]|INTEGER"},
            {"SELECT r, TYPEOF(r[0]) FROM (SELECT ARRAY_INTERSECTION([2::DOUBLE, 2], [2]) r)",
                "[2.000000000000000e+00]|DOUBLE"},
            {"SELECT ARRAY_INTERSECTION([9007199254740993::DOUBLE, 1], [9007199254740993, 1])",
                "[9007199254740993,1]"},
            {"SELECT ARRAY_INTERSECTION([9007199254740993, 9007199254740992], [9007199254740993::DOUBLE])",
                "[9007199254740993]"},
            {"SELECT ARRAY_INTERSECTION([[2]], [[2::DOUBLE]])", "[[2.000000000000000e+00]]"},
            {"SELECT ARRAY_INTERSECTION([0.3], [0.1::DOUBLE + 0.2::DOUBLE])", "[]"},
            {"SELECT ARRAY_INTERSECTION(ARRAY_CONSTRUCT(NULL, 1), ARRAY_CONSTRUCT(1, NULL))", "[1,undefined]"},
        });
    }

    @Test
    public void exceptRemovesTheEarliestMatch() {
        assertCells(new String[][] {
            {"SELECT ARRAY_EXCEPT([12345678901234567890], [12345678901234567890::DOUBLE])", "[]"},
            {"SELECT ARRAY_EXCEPT([12345678901234567890], [1.2345678901234567e19])", "[12345678901234567890]"},
            {"SELECT r, TYPEOF(r[0]) FROM (SELECT ARRAY_EXCEPT([2::DOUBLE, 2, 3], [2]) r)", "[2,3]|INTEGER"},
            {"SELECT ARRAY_EXCEPT([9007199254740993, 9007199254740992], [9007199254740993::DOUBLE])",
                "[9007199254740992]"},
            {"SELECT ARRAY_EXCEPT([9007199254740993::DOUBLE, 9007199254740993], [9007199254740992, 9007199254740992])",
                "[9007199254740993]"},
            {"SELECT ARRAY_EXCEPT([[2]], [[2::DOUBLE]])", "[]"},
            {"SELECT ARRAY_EXCEPT([1, 1, 1e0], [1])", "[1,1]"},
        });
    }
}
