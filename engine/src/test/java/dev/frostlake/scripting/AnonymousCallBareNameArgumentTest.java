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

package dev.frostlake.scripting;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A name written bare in the arguments of a CALL of a procedure the CALL defines for itself, where a block's value is
 * such a CALL, is no block variable but an identifier the CALL's query cannot resolve (live-verified): refused when
 * the value is reached, as its EXPRESSION_ERROR, its place counted in the query the value compiles as - after
 * {@code SELECT } for a RETURN, and the assignment's lead-in besides for a value given to a variable - and, for a LET
 * or a DECLARE without a type, while the block compiles, at its place in the block. Bound as {@code :y} it is the
 * variable.
 */
public class AnonymousCallBareNameArgumentTest extends MeasuredCellsTestSupport {

    private static final String CALLED =
        "(WITH p AS PROCEDURE (a INT) RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN a; END' CALL p(";

    private static String block(final String declare, final String body) {
        return "EXECUTE IMMEDIATE $$DECLARE " + declare + " BEGIN " + body + " END$$";
    }

    @Test
    public void bareNamesAreRefusedWhereTheValueIsReached() {
        engine.execute("CREATE OR REPLACE TABLE t (a INT)");
        assertCells(new String[][] {
            {block("y INT := 4;", "RETURN " + CALLED + "y));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 93 | invalid identifier 'Y'"},
            {block("y INT := 4;", "RETURN " + CALLED + "y + 1));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 93 | invalid identifier 'Y'"},
            {block("y INT := 4;", "RETURN " + CALLED + "a => y));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 98 | invalid identifier 'Y'"},
            {block("y INT := 4;", "RETURN 1 + " + CALLED + "y));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 97 | invalid identifier 'Y'"},
            {block("y INT := 4;", "RETURN " + CALLED + "zz));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 93 | invalid identifier 'ZZ'"},
            {block("y INT := 4;", "RETURN " + CALLED + "\"y\"));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 93 | invalid identifier '\"y\"'"},
            {block("y INT := 4;", "RETURN " + CALLED + "t.a));"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : SQL compilation "
                    + "error: error line 1 at position 93 | invalid identifier 'T.A'"},
            {block("y INT := 4; x INT;", "x := " + CALLED + "y)); RETURN x;"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 38 : SQL compilation "
                    + "error: error line 1 at position 101 | invalid identifier 'Y'"},
            {block("y INT := 4;", "LET x INT := " + CALLED + "y)); RETURN x;"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 39 : SQL compilation "
                    + "error: error line 1 at position 101 | invalid identifier 'Y'"},
            {block("y INT := 4; x INT := " + CALLED + "y));", "RETURN x;"),
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 29 : SQL compilation "
                    + "error: error line 1 at position 101 | invalid identifier 'Y'"},
        });
    }

    @Test
    public void anUntypedDeclarationRefusesThemAsTheBlockCompiles() {
        assertCells(new String[][] {
            {block("y INT := 4;", "LET x := " + CALLED + "y)); RETURN x;"),
                "REFUSED SQL compilation error: error line 1 at position 121 | invalid identifier 'Y'"},
            {block("y INT := 4;", "LET x := " + CALLED + "1 + zz + y)); RETURN x;"),
                "REFUSED SQL compilation error: error line 1 at position 125 | invalid identifier 'ZZ'"},
            {block("y INT := 4; x := " + CALLED + "y));", "RETURN x;"),
                "REFUSED SQL compilation error: error line 1 at position 111 | invalid identifier 'Y'"},
            {block("y INT := 4;", "FOR i IN 1 TO 2 DO LET x := " + CALLED + "i)); END FOR; RETURN 1;"),
                "REFUSED SQL compilation error: error line 1 at position 140 | invalid identifier 'I'"},
        });
    }

    @Test
    public void boundNamesAndUnreachedValuesAnswer() {
        assertCells(new String[][] {
            {block("y INT := 4;", "RETURN " + CALLED + ":y));"), "4"},
            {block("y INT := 4;", "RETURN " + CALLED + "1));"), "1"},
            {block("y INT := 4;", "RETURN 7; RETURN " + CALLED + "y));"), "7"},
            {block("y INT := 4;", "IF (y > 100) THEN RETURN " + CALLED + "y)); END IF; RETURN 0;"), "0"},
        });
    }
}
