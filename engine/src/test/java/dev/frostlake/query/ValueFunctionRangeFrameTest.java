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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The RANGE frames FIRST_VALUE, LAST_VALUE and NTH_VALUE refuse. Each takes every ROWS frame and the whole
 * partition. LAST_VALUE refuses a RANGE frame that ends at the current row, at the frame; FIRST_VALUE one that
 * starts at it, at the OVER keyword and in LAST_VALUE's name; NTH_VALUE both, and every other RANGE frame in the
 * sentence that echoes the frame - all with code 2303 (live-verified). NTH_VALUE ... FROM LAST and FROM FIRST
 * are answered.
 */
public class ValueFunctionRangeFrameTest extends MeasuredCellsTestSupport {

    private static final String CUMULATIVE = "REFUSED SQL compilation error: error line 1 at position ";

    @BeforeEach
    public void fill() {
        engine.execute("CREATE OR REPLACE TABLE wt (id INT, x INT)");
        engine.execute("INSERT INTO wt VALUES (1, 10), (2, NULL), (3, 30), (4, 40)");
    }

    private static String ordered(final String item) {
        return "SELECT " + item + " FROM wt ORDER BY id";
    }

    @Test
    public void theRefusedFrames() {
        assertCells(new String[][] {
            {ordered("FIRST_VALUE(x) OVER (ORDER BY id RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING)"),
                CUMULATIVE + "22 | Cumulative window frame unsupported for function LAST_VALUE"},
            {ordered("LAST_VALUE(x) OVER (ORDER BY id RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)"),
                CUMULATIVE + "39 | Cumulative window frame unsupported for function LAST_VALUE"},
            {ordered("LAST_VALUE(x) OVER (ORDER BY id RANGE UNBOUNDED PRECEDING)"),
                CUMULATIVE + "39 | Cumulative window frame unsupported for function LAST_VALUE"},
            {ordered("LAST_VALUE(x) IGNORE NULLS OVER (ORDER BY id RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)"),
                CUMULATIVE + "52 | Cumulative window frame unsupported for function LAST_VALUE"},
            {ordered("FIRST_VALUE(x) IGNORE NULLS OVER (ORDER BY id RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING)"),
                CUMULATIVE + "35 | Cumulative window frame unsupported for function LAST_VALUE"},
            {ordered("NTH_VALUE(x, 2) OVER (ORDER BY id RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING)"),
                CUMULATIVE + "23 | Cumulative window frame unsupported for function NTH_VALUE"},
            {ordered("NTH_VALUE(x, 2) OVER (ORDER BY id RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)"),
                CUMULATIVE + "41 | Cumulative window frame unsupported for function NTH_VALUE"},
            {ordered("NTH_VALUE(x, 2) OVER (ORDER BY id RANGE UNBOUNDED PRECEDING)"),
                CUMULATIVE + "41 | Cumulative window frame unsupported for function NTH_VALUE"},
            {ordered("NTH_VALUE(x, 2) OVER (ORDER BY id RANGE BETWEEN 1 PRECEDING AND 1 FOLLOWING)"),
                CUMULATIVE + "41 | RANGE BETWEEN 1 PRECEDING AND 1 FOLLOWING window frame unsupported for function"
                + " NTH_VALUE"},
        });
    }

    @Test
    public void theFramesTheyTake() {
        assertAnswer("40 ;; 40 ;; 40 ;; 40",
            ordered("LAST_VALUE(x) OVER (ORDER BY id RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING)"));
        assertAnswer("10 ;; 10 ;; 10 ;; 10",
            ordered("FIRST_VALUE(x) OVER (ORDER BY id RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)"));
        assertAnswer("40 ;; 40 ;; 40 ;; 40",
            ordered("LAST_VALUE(x) OVER (ORDER BY id ROWS BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING)"));
        assertAnswer("10 ;; null ;; 30 ;; 40",
            ordered("FIRST_VALUE(x) OVER (ORDER BY id ROWS BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING)"));
        assertAnswer("10 ;; null ;; 30 ;; 40",
            ordered("LAST_VALUE(x) OVER (ORDER BY id RANGE BETWEEN 1 PRECEDING AND CURRENT ROW)"));
        assertAnswer("40 ;; 40 ;; 40 ;; 40",
            ordered("LAST_VALUE(x) OVER (ORDER BY id RANGE BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING)"));
        assertAnswer("40 ;; 40 ;; 40 ;; 40", ordered("LAST_VALUE(x) OVER (ORDER BY id)"));
        assertAnswer("30 ;; 30 ;; 30 ;; 30", ordered("NTH_VALUE(x, 2) FROM LAST OVER (ORDER BY id)"));
        assertAnswer("null ;; null ;; null ;; null", ordered("NTH_VALUE(x, 2) FROM FIRST OVER (ORDER BY id)"));
        assertAnswer("30 ;; 30 ;; 30 ;; 30", ordered("NTH_VALUE(x, 2) FROM LAST OVER (ORDER BY id RANGE BETWEEN"
            + " UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING)"));
    }
}
