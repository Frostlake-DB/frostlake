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
package dev.frostlake.udf;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A SQL function's query body that frames a window function the function does not take is refused at CREATE where
 * the body writes the frame: the blanks the body opens with count, and no frame character stands before its first
 * line, unlike a syntax error's or a name's place (live-verified).
 */
public class SqlUdfWindowFrameRefusalPlaceTest extends MeasuredCellsTestSupport {

    private static final String CUMULATIVE = "Cumulative window frame unsupported for function MEDIAN";

    @Test
    public void bodyOpenedWithBlanks() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 18 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION fmed(y INT) RETURNS INT AS ' SELECT MEDIAN(y) OVER (ORDER BY y)'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 20 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION fmed(y INT) RETURNS INT AS '   SELECT MEDIAN(y) OVER (ORDER BY y)'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 18 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION fmed(y INT) RETURNS INT AS $$ SELECT MEDIAN(y) OVER (ORDER BY y)$$");
        assertAnswer("REFUSED SQL compilation error: error line 2 at position 18 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION fmed(y INT) RETURNS INT AS '\n SELECT MEDIAN(y) OVER (ORDER BY y)'");
    }

    @Test
    public void bodyOpenedWithItsQuery() {
        engine.execute("CREATE OR REPLACE TABLE t (a INT, b INT)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 17 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION fmed(y INT) RETURNS INT AS 'SELECT MEDIAN(y) OVER (ORDER BY y)'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 17 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION f1(y INT) RETURNS INT AS 'SELECT MEDIAN(a) OVER (ORDER BY a) FROM t'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 17 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION f1(y INT) RETURNS TABLE (a INT) AS 'SELECT MEDIAN(a) OVER (ORDER BY a) FROM t'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 32 | " + CUMULATIVE,
            "CREATE OR REPLACE FUNCTION f1(y INT) RETURNS INT AS 'SELECT a FROM t WHERE MEDIAN(a) OVER (ORDER BY a) > 1'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 34 | Sliding window frame unsupported "
                + "for function MEDIAN",
            "CREATE OR REPLACE FUNCTION f1(y INT) RETURNS INT AS 'SELECT MEDIAN(a) OVER (ORDER BY a ROWS BETWEEN 1 "
                + "PRECEDING AND 1 FOLLOWING) FROM t'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 33 | Sliding window frame unsupported "
                + "for function NTILE",
            "CREATE OR REPLACE FUNCTION f1(y INT) RETURNS INT AS 'SELECT NTILE(2) OVER (ORDER BY a ROWS BETWEEN 1 "
                + "PRECEDING AND CURRENT ROW) FROM t'");
    }

    @Test
    public void aNamesPlaceKeepsTheFrame() {
        engine.execute("CREATE OR REPLACE TABLE t (a INT, b INT)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 8 | invalid identifier 'NOSUCH'",
            "CREATE OR REPLACE FUNCTION f1(y INT) RETURNS INT AS 'SELECT nosuch FROM t'");
    }
}
