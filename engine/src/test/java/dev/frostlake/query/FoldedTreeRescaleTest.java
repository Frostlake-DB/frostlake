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
 * A sum's operand rescaled to the sum's scale past 38 digits is refused naming that operand, measured against the
 * account: a folded constant sum the outer sum rescales is left to the row as a constant leaf is, and the bound is
 * the 38 digits rather than the 128-bit carrier ({@code a + 0.5} over 1e37 is refused).
 */
public class FoldedTreeRescaleTest extends MeasuredCellsTestSupport {

    private static final String SB16 = "REFUSED Number out of representable range: type FIXED[SB16]";

    @Test
    public void foldedInnerSums() {
        assertCells(new String[][] {
            {"SELECT (1e37::NUMBER(38,0) + 0) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 10000000000000000000000000000000000000"},
            {"SELECT (1e37::NUMBER(38,0) + 1) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 10000000000000000000000000000000000001"},
            {"SELECT (1e37::NUMBER(38,0) - 0) - 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 10000000000000000000000000000000000000"},
            {"SELECT (1e35::NUMBER(38,0) * 1) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 100000000000000000000000000000000000"},
            {"SELECT -(1e37::NUMBER(38,0) + 0) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value -10000000000000000000000000000000000000"},
            {"SELECT ((1e37::NUMBER(38,0) + 0) + 0) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 10000000000000000000000000000000000000"},
            {"SELECT 1::NUMBER(38,6) + (1e37::NUMBER(38,0) + 5)",
                SB16 + "(38,6){not null}, value 10000000000000000000000000000000000005"},
            {"SELECT (1e30::NUMBER(38,0) + 0) + 1::NUMBER(38,6)", "1000000000000000000000000000001.000000"},
            {"SELECT (1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) - 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3)) "
                + "+ 1e37::NUMBER(38,0)",
                SB16 + "(38,6){not null}, value 10000000000000000000000000000000000000"},
        });
    }

    @Test
    public void rescaleBoundIsThirtyEightDigits() {
        assertCells(new String[][] {
            {"SELECT (99999999999999999999999999999999::NUMBER(38,0) + 1) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 100000000000000000000000000000000"},
            {"SELECT 100000000000000000000000000000000::NUMBER(38,0) + 1::NUMBER(38,6)",
                SB16 + "(38,6){not null}, value 100000000000000000000000000000000"},
            {"SELECT a + 1::NUMBER(38,6) FROM (SELECT 150000000000000000000000000000000::NUMBER(38,0) a)",
                SB16 + "(38,6){not null}, value 150000000000000000000000000000000"},
            {"SELECT 99000000000000000000000000000000::NUMBER(38,0) + 1::NUMBER(38,6)",
                "99000000000000000000000000000001.000000"},
            {"SELECT a + 0.5 FROM (SELECT 1e37::NUMBER(38,0) a)",
                SB16 + "(38,1){not null}, value 10000000000000000000000000000000000000"},
            {"SELECT a % 0.5 FROM (SELECT 1e37::NUMBER(38,0) a)",
                SB16 + "(38,1){not null}, value 10000000000000000000000000000000000000"},
        });
    }
}
