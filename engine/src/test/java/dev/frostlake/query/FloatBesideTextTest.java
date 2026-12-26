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

/** A text beside a FLOAT converts to FLOAT and the two compare as doubles, in every construct that compares. */
public class FloatBesideTextTest extends MeasuredCellsTestSupport {

    @Test
    public void digitsPastTheDoubleTellNothingApart() {
        assertCells(new String[][] {
            {"SELECT 0.1::FLOAT = '0.1', 9007199254740993::FLOAT = '9007199254740993', 1e0::FLOAT = "
                    + "'1.0000000000000000001'",
                "true|true|true"},
            {"SELECT 0.1::FLOAT = '0.10000000000000001', '100000000000000000001' = 1e20::FLOAT, 0.1::FLOAT "
                    + "<> '0.2'",
                "true|true|true"},
            {"SELECT 0.1::FLOAT < '0.10000000000000001', 0.1::FLOAT >= '0.10000000000000001', '0.3' > "
                    + "0.1::FLOAT",
                "false|true|true"},
            {"SELECT 0.1::FLOAT IN ('0.10000000000000001'), 0.1::FLOAT BETWEEN '0.10000000000000001' AND "
                    + "'1', NULLIF(0.1::FLOAT, '0.10000000000000001'), DECODE(0.1::FLOAT, '0.10000000000000001', 'y', "
                    + "'n')",
                "true|true|null|y"},
            {"SELECT a.f FROM (SELECT 0.1::FLOAT AS f) a JOIN (SELECT '0.10000000000000001' AS s) b ON a.f = "
                    + "b.s",
                "0.1"},
            {"SELECT f FROM (SELECT 0.1::FLOAT AS f) WHERE f IN (SELECT '0.10000000000000001')",
                "0.1"},
            {"SELECT 1.5::FLOAT = '1.5d', 'NaN'::FLOAT = 'nan', 'inf'::FLOAT > '1'",
                "true|true|true"},
            {"SELECT 1::FLOAT < '1e400' AS b",
                "true"},
            {"SELECT 1::FLOAT = 'abc'",
                "REFUSED Numeric value 'abc' is not recognized"},
            {"SELECT 1::NUMBER(38,20) = '1.0000000000000000001'",
                "false"}
        });
    }
}
