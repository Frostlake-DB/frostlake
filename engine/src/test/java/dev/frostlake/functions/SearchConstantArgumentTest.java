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
 * SEARCH's search string, its second argument, is a text literal, NULL or a variable: anything else is refused
 * while the statement compiles, "argument 1 to function SEARCH needs to be constant, found '…'" (1015 / 22023), the
 * argument printed as the plan holds it — an outer query's column as {@code CORRELATION(O.A)}, ahead of the
 * correlation judgement — and any other literal is "argument needs to be a string: '1'" (1045 / 22023). Every
 * answer is live-verified.
 */
public class SearchConstantArgumentTest extends MeasuredCellsTestSupport {

    private static final String NOT_CONSTANT =
        "REFUSED SQL compilation error: | argument 1 to function SEARCH needs to be constant, found ";

    private static final String NOT_A_STRING = "REFUSED SQL compilation error: | argument needs to be a string: '1'";

    private void tables() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, a VARCHAR)");
        engine.execute("INSERT INTO o VALUES (1, 'foo'), (2, 'bar')");
        engine.execute("CREATE OR REPLACE TABLE i (s VARCHAR, n INT)");
        engine.execute("INSERT INTO i VALUES ('foo baz', 1), ('qux', 2)");
        engine.execute("CREATE OR REPLACE TABLE e (s VARCHAR, n INT)");
    }

    @Test
    public void anOuterColumnIsPrintedAsItsCorrelation() {
        tables();
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, o.a))",
                NOT_CONSTANT + "'CORRELATION(O.A)'"},
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, a))",
                NOT_CONSTANT + "'CORRELATION(O.A)'"},
            {"SELECT COUNT(*) FROM o o2 WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, o2.a))",
                NOT_CONSTANT + "'CORRELATION(O2.A)'"},
            {"SELECT COUNT(*) FROM o WHERE o.id IN (SELECT 1 FROM i WHERE SEARCH(i.s, o.a))",
                NOT_CONSTANT + "'CORRELATION(O.A)'"},
            {"SELECT (SELECT COUNT(*) FROM i WHERE SEARCH(i.s, o.a)) FROM o",
                NOT_CONSTANT + "'CORRELATION(O.A)'"},
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, o.a || 'x'))",
                NOT_CONSTANT + "'CORRELATION(O.A) || 'x''"},
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, UPPER(o.a)))",
                NOT_CONSTANT + "'UPPER(CORRELATION(O.A))'"},
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, o.a, "
                + "ANALYZER => 'NO_OP_ANALYZER'))",
                NOT_CONSTANT + "'CORRELATION(O.A)'"},
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(o.a, i.s))",
                NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, 'foo'))",
                "2"},
        });
    }

    @Test
    public void aColumnOrAComputedValueIsNoConstant() {
        tables();
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM o WHERE SEARCH(o.a, o.a)", NOT_CONSTANT + "'O.A'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(s, s)", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i AS x WHERE SEARCH(x.s, x.s)", NOT_CONSTANT + "'X.S'"},
            {"SELECT COUNT(*) FROM e WHERE SEARCH(e.s, e.s)", NOT_CONSTANT + "'E.S'"},
            {"SELECT SEARCH(i.s, i.s) FROM i", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.n)", NOT_CONSTANT + "'I.N'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.n, i.s)", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, UPPER(i.s))", NOT_CONSTANT + "'UPPER(I.S)'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, SUBSTR(i.s, 1, 3))", NOT_CONSTANT + "'SUBSTR(I.S, 1, 3)'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.s || 'x')", NOT_CONSTANT + "'I.S || 'x''"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, 'f' || 'oo')", NOT_CONSTANT + "''f' || 'oo''"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.s::VARCHAR(10))",
                NOT_CONSTANT + "'CAST(I.S AS VARCHAR(10))'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, 'foo'::VARCHAR)", NOT_CONSTANT + "''foo''"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, CURRENT_USER())", NOT_CONSTANT + "'CURRENT_USER()'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, UUID_STRING())", NOT_CONSTANT + "'UUID_STRING()'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, IFF(i.n > 1, 'a', 'b'))",
                NOT_CONSTANT + "'IFF(I.N > 1, 'a', 'b')'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, NULL::VARCHAR)",
                NOT_CONSTANT + "'SYSTEM$NULL_TO_TEXT(null)'"},
            {"SELECT COUNT(*) FROM i GROUP BY i.s HAVING SEARCH(i.s, i.s)", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM o JOIN i ON SEARCH(i.s, o.a)", NOT_CONSTANT + "'O.A'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH((i.s, i.n), i.s)", NOT_CONSTANT + "'I.S'"},
        });
    }

    @Test
    public void theStringIsJudgedBeforeTheOptionsAndAfterItsOwnCalls() {
        tables();
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.s, NOSUCH => 'x')", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.s, ANALYZER => i.s)", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.s, 'x')", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, i.s) AND 1 = 'x'", NOT_CONSTANT + "'I.S'"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, ABS(i.s, 1))",
                "REFUSED SQL compilation error: error line 1 at position 41 | too many arguments for function "
                    + "[ABS(I.S, 1)] expected 1, got 2"},
        });
    }

    @Test
    public void aLiteralOrAVariableIsAConstant() {
        tables();
        engine.execute("SET v = 'foo'");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, 'foo')", "1"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, ('foo'))", "1"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, $$foo$$)", "1"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, NULL)", "0"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, $v)", "1"},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, 5)", NOT_A_STRING},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, -5)", NOT_A_STRING},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, 1.5)", NOT_A_STRING},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, TRUE)", NOT_A_STRING},
            {"SELECT COUNT(*) FROM i WHERE SEARCH(i.s, X'41')", NOT_A_STRING},
        });
    }

    @Test
    public void theCodes() {
        tables();
        assertAnswer("1015 22023", "BEGIN SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE SEARCH(i.s, "
            + "o.a)); RETURN 'none'; EXCEPTION WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE; END");
        assertAnswer("1045 22023", "BEGIN SELECT COUNT(*) FROM i WHERE SEARCH(i.s, 5); RETURN 'none'; EXCEPTION "
            + "WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE; END");
    }
}
