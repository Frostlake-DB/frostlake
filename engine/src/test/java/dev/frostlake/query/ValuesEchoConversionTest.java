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
 * How a refused VALUES item is echoed where the plan rewrites it: a constant seed folds, a text read as a number or a
 * timestamp is spelled with its conversion, a session variable is named in upper case and a bind as written. The
 * argument types of the items before the refused one are judged first.
 */
public class ValuesEchoConversionTest extends MeasuredCellsTestSupport {

    @Test
    public void theEchoIsThePlans() {
        engine.execute("SET v = 'abc'");
        assertAnswer("REFUSED SQL compilation error: | Invalid expression [RANDOM(2)] in VALUES clause",
            "SELECT * FROM VALUES (RANDOM(1 + 1))");
        assertAnswer("REFUSED SQL compilation error: | Invalid expression [1 + (CAST(TO_NUMBER('abc', 18, 5) AS "
            + "NUMBER(18,5)))] in VALUES clause",
            "SELECT * FROM VALUES (1 + 'abc')");
        assertAnswer("REFUSED SQL compilation error: | Invalid expression [DATE_ADDDAYSTOTIMESTAMP(1, CAST('x' AS "
            + "TIMESTAMP_NTZ(9)))] in VALUES clause",
            "SELECT * FROM VALUES (DATEADD(day, 1, 'x'))");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid expression [TO_NUMBER($V)] in VALUES clause",
            "SELECT * FROM VALUES ($v::INT)");
        assertEngineAnswer("REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 30 : SQL compilation "
            + "error: | Invalid expression [TO_NUMBER(:v)] in VALUES clause",
            "BEGIN LET v VARCHAR := 'abc'; SELECT * FROM VALUES (:v::INT); END");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid expression [1.5 - (CAST(TO_NUMBER('abc', 18, 5) AS "
            + "NUMBER(18,5)))] in VALUES clause",
            "SELECT * FROM VALUES (1.5 - 'abc')");
        assertEngineAnswer("3",
            "SELECT * FROM VALUES (1 + '2')");
    }

    @Test
    public void anEarlierItemIsJudgedFirst() {
        engine.execute("CREATE TABLE two (a INT, b INT)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 22 | Invalid argument types for function "
            + "'BOOLAND': (BOOLEAN, BOOLEAN)",
            "SELECT * FROM VALUES (BOOLAND(TRUE, TRUE), RANDOM())");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 24 | Invalid argument types for function "
            + "'BOOLAND': (BOOLEAN, BOOLEAN)",
            "INSERT INTO two VALUES (BOOLAND(TRUE, TRUE), RANDOM())");
        assertEngineAnswer("REFUSED SQL compilation error: | Invalid expression [RANDOM()] in VALUES clause",
            "SELECT * FROM VALUES (RANDOM(), BOOLAND(TRUE, TRUE))");
    }
}
