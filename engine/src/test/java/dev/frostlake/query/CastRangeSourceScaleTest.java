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
 * A cast of an exact NUMBER past its target names the value at the scale of the source's type, trailing zeros and
 * all, measured against the account: a quotient at its derived scale, a scaled column and a sum or product of one at
 * theirs, where a literal written with zeros is a number of its own digits.
 */
public class CastRangeSourceScaleTest extends MeasuredCellsTestSupport {

    private static final String LEAD = "REFUSED Number out of representable range: type FIXED";

    @Test
    public void quotients() {
        assertCells(new String[][] {
            {"SELECT (1234567.1234 / 1)::NUMBER(10,4)", LEAD + "[SB8](10,4){not null}, value 1234567.1234000000"},
            {"SELECT (12345671234 / 1000)::NUMBER(10,4)", LEAD + "[SB8](10,4){not null}, value 12345671.234000"},
            {"SELECT CAST(1000 / 1 AS NUMBER(2,0))", LEAD + "[SB2](2,0){not null}, value 1000.000000"},
            {"SELECT (1000 / 3)::NUMBER(2,0)", LEAD + "[SB2](2,0){not null}, value 333.333333"},
            {"SELECT (1000.5 / 1)::NUMBER(2,0)", LEAD + "[SB2](2,0){not null}, value 1000.5000000"},
            {"SELECT DIV0(1000, 1)::NUMBER(2,0)", LEAD + "[SB2](2,0){not null}, value 1000.000000"},
            {"SELECT (1000 / 1)::NUMBER(4,1)", LEAD + "[SB2](4,1){not null}, value 1000.000000"},
            {"SELECT (1234567.1234 / 3)::NUMBER(10,4)", "411522.3745"},
        });
    }

    @Test
    public void columnsAndLiterals() {
        engine.execute("CREATE OR REPLACE TABLE cs (a NUMBER(10,2), b NUMBER(10,0))");
        engine.execute("INSERT INTO cs VALUES (1000, 1000)");
        assertCells(new String[][] {
            {"SELECT a::NUMBER(2,0) FROM cs", LEAD + "[SB2](2,0){nullable}, value 1000.00"},
            {"SELECT (a + 0)::NUMBER(2,0) FROM cs", LEAD + "[SB2](2,0){nullable}, value 1000.00"},
            {"SELECT (a * 1)::NUMBER(2,0) FROM cs", LEAD + "[SB2](2,0){nullable}, value 1000.00"},
            {"SELECT (a / 1)::NUMBER(2,0) FROM cs", LEAD + "[SB2](2,0){nullable}, value 1000.00000000"},
            {"SELECT (b / 1)::NUMBER(5,2) FROM cs", LEAD + "[SB4](5,2){nullable}, value 1000.000000"},
            {"SELECT CAST(1000.00 AS NUMBER(10,2))::NUMBER(2,0)", LEAD + "[SB2](2,0){not null}, value 1000.00"},
            {"SELECT (1000.00 + 0)::NUMBER(2,0)", LEAD + "[SB2](2,0){not null}, value 1000"},
            {"SELECT (1234567.5 * 1)::NUMBER(6,0)", LEAD + "[SB4](6,0){not null}, value 1234567.5"},
        });
    }
}
