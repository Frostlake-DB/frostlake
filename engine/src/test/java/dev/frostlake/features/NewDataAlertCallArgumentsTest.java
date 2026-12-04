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

package dev.frostlake.features;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * An alert on new data whose condition is a CALL compiles the CALL before it refuses the procedure (live-verified):
 * each argument first, a name or a function nothing resolves placed from the CALL's first word, then the name it
 * calls, then the procedure's arity and argument types. An argument is compiled, never evaluated, and a CALL that
 * compiles is refused as a procedure call.
 */
public class NewDataAlertCallArgumentsTest extends MeasuredCellsTestSupport {

    private static final String PROCEDURE_OR_VALUES =
        "REFUSED Streaming alert condition must not call a stored procedure or query from a VALUES clause";

    private static String alert(final String call) {
        return "CREATE ALERT aw WAREHOUSE = COMPUTE_WH IF (EXISTS (" + call + ")) THEN SELECT 1";
    }

    @Test
    public void theCallIsCompiledBeforeItIsRefused() {
        engine.execute("CREATE OR REPLACE TABLE t (a INT)");
        engine.execute("CREATE OR REPLACE PROCEDURE p1() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'");
        engine.execute("CREATE OR REPLACE PROCEDURE p2(x INT) RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN x; END'");
        assertCells(new String[][] {
            {alert("CALL p1(1)"),
                "REFUSED SQL compilation error: error line 0 at position -1 | too many arguments for function "
                    + "[P1(1)] expected 0, got 1"},
            {alert("CALL p2()"),
                "REFUSED SQL compilation error: error line 0 at position -1 | Invalid argument types for function "
                    + "'P2': ()"},
            {alert("CALL p2(1, 2)"),
                "REFUSED SQL compilation error: error line 0 at position -1 | too many arguments for function "
                    + "[P2(1, 2)] expected 1, got 2"},
            {alert("CALL p2(zz => 1)"),
                "REFUSED SQL compilation error: error line 0 at position -1 | named arguments [ZZ] do not match any "
                    + "signature for function P2"},
            {alert("CALL p2(TO_DATE('2020-01-01'))"),
                "REFUSED SQL compilation error: error line 0 at position -1 | Invalid argument types for function "
                    + "'P2': (DATE)"},
            {alert("CALL p2(nosuchcol)"),
                "REFUSED SQL compilation error: error line 1 at position 8 | invalid identifier 'NOSUCHCOL'"},
            {alert("CALL p1(nosuchcol)"),
                "REFUSED SQL compilation error: error line 1 at position 8 | invalid identifier 'NOSUCHCOL'"},
            {alert("CALL nosuchproc(nosuchcol)"),
                "REFUSED SQL compilation error: error line 1 at position 16 | invalid identifier 'NOSUCHCOL'"},
            {alert("CALL p2((SELECT nosuchcol FROM t))"),
                "REFUSED SQL compilation error: error line 1 at position 16 | invalid identifier 'NOSUCHCOL'"},
            {alert("CALL p2(nosuchfn(1))"), "REFUSED SQL compilation error: | Unknown function NOSUCHFN."},
            {alert("CALL nosuchproc(1)"), "REFUSED SQL compilation error: | Unknown function NOSUCHPROC."},
            {alert("CALL p2(1)"), PROCEDURE_OR_VALUES},
            {alert("CALL p2('abc')"), PROCEDURE_OR_VALUES},
            {alert("CALL p2(x => 1)"), PROCEDURE_OR_VALUES},
            {alert("CALL p2(1/0)"), PROCEDURE_OR_VALUES},
            {alert("CALL p2(:v)"), PROCEDURE_OR_VALUES},
        });
    }
}
