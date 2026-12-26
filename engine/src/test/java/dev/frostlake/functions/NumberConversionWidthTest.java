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
 * The precision and scale of TO_NUMBER and its family are numbers written out: an expression, a column or a value of
 * another kind there is refused while the statement compiles, over an empty table too (live-verified).
 */
public class NumberConversionWidthTest extends MeasuredCellsTestSupport {

    private static String notConstant(final int argument, final String function, final String found) {
        return "REFUSED SQL compilation error: | argument " + argument + " to function " + function
            + " needs to be constant, found '" + found + "'";
    }

    @Test
    public void anExpressionIsNoConstant() {
        engine.execute("CREATE TABLE f (s VARCHAR, n INT)");
        assertCells(new String[][] {
            {"SELECT TO_NUMBER('12', NULL::INT)", notConstant(2, "TO_NUMBER", "SYSTEM$NULL_TO_FIXED(null)")},
            {"SELECT TO_NUMBER('12.5', 5, NULL::INT)", notConstant(3, "TO_NUMBER", "SYSTEM$NULL_TO_FIXED(null)")},
            {"SELECT TO_NUMBER('12', NULL::FLOAT)", notConstant(2, "TO_NUMBER", "SYSTEM$NULL_TO_REAL(null)")},
            {"SELECT TO_NUMBER('12', NULL::VARIANT)", notConstant(2, "TO_NUMBER", "SYSTEM$NULL_TO_VARIANT(null)")},
            {"SELECT TO_DECIMAL('12', NULL::NUMBER(3,1))", notConstant(2, "TO_DECIMAL", "SYSTEM$NULL_TO_FIXED(null)")},
            {"SELECT TO_NUMBER('12', NULL::INT, 0)", notConstant(2, "TO_NUMBER", "SYSTEM$NULL_TO_FIXED(null)")},
            {"SELECT TRY_TO_NUMBER('12', NULL::INT)", notConstant(2, "TO_NUMBER", "SYSTEM$NULL_TO_FIXED(null)")},
            {"SELECT TO_NUMBER('12', NULL::VARCHAR), TO_NUMBER('12.5', 5, NULL::INT)",
                notConstant(3, "TO_NUMBER", "SYSTEM$NULL_TO_FIXED(null)")},
            {"SELECT TO_NUMBER('12', NULLIF(5,5))", notConstant(2, "TO_NUMBER", "NULLIF(5, 5)")},
            {"SELECT TO_NUMBER('12', 1+1)", notConstant(2, "TO_NUMBER", "1 + 1")},
            {"SELECT TO_NUMERIC('12', 1+1)", notConstant(2, "TO_NUMERIC", "1 + 1")},
            {"SELECT TRY_TO_DECIMAL('12', 1+1, 0)", notConstant(2, "TO_DECIMAL", "1 + 1")},
            {"SELECT TO_NUMBER('12', '99', 5, 1 + 1)", notConstant(4, "TO_NUMBER", "1 + 1")},
            {"SELECT TO_NUMBER('12', +5)", notConstant(2, "TO_NUMBER", "UNARY PLUS(5)")},
            {"SELECT TO_NUMBER('12', 5::INT)", notConstant(2, "TO_NUMBER", "CAST(5 AS NUMBER(38,0))")},
            {"SELECT TO_NUMBER('12', ABS(5))", notConstant(2, "TO_NUMBER", "ABS(5)")},
            {"SELECT TO_NUMBER(s, n) FROM f", notConstant(2, "TO_NUMBER", "F.N")},
            {"SELECT TO_NUMBER(s, 10, n) FROM f", notConstant(3, "TO_NUMBER", "F.N")},
        });
    }

    @Test
    public void aConstantIsAWholeNumberInRange() {
        engine.execute("CREATE TABLE f (s VARCHAR, n INT)");
        engine.execute("SET p = 5");
        assertCells(new String[][] {
            {"SELECT TO_NUMBER('12', TRUE)", "REFUSED SQL compilation error: | argument 2 to function TO_NUMBER needs to be "
                + "an integer, found: 'TRUE'"},
            {"SELECT TO_NUMBER('12', 39) FROM f", "REFUSED Invalid number precision 39 in cast function 'TO_NUMBER', must be "
                + "between 1 and 38."},
            {"SELECT TRY_TO_DECIMAL(NULL, 39) FROM f", "REFUSED Invalid number precision 39 in cast function 'TO_DECIMAL', "
                + "must be between 1 and 38."},
            {"SELECT TO_NUMBER('12', -1)", "REFUSED Invalid number precision -1 in cast function 'TO_NUMBER', must be "
                + "between 1 and 38."},
            {"SELECT TO_NUMBER('12', 5, 6) FROM f", "REFUSED Invalid number scale 6 in cast function 'TO_NUMBER', must be "
                + "between 0 and 5."},
            {"SELECT TO_NUMBER('12', 38, 38) FROM f", "REFUSED Invalid number scale 38 in cast function 'TO_NUMBER', must be "
                + "between 0 and 37."},
            {"SELECT TO_NUMBER('12', 0) FROM f", ""},
            {"SELECT TO_NUMBER('12', 5.0), TO_NUMBER('12', (5)), TO_NUMBER('12', $p)", "12|12|12"},
        });
    }

    @Test
    public void aDoubleFormatIsAText() {
        engine.execute("CREATE TABLE f (s VARCHAR, n INT)");
        final String refused = "REFUSED SQL compilation error: | Format argument for function 'TO_DOUBLE' needs to be a "
            + "string";
        assertAnswer(refused, "SELECT TO_DOUBLE('12', NULL::INT)");
        assertAnswer(refused, "SELECT TO_DOUBLE('12', 1 + 1)");
        assertAnswer(refused, "SELECT TRY_TO_DOUBLE('12', 5)");
        assertAnswer(refused, "SELECT TO_DOUBLE(s, n) FROM f");
    }

    @Test
    public void aDecfloatFormatIsAText() {
        final String refused = "REFUSED SQL compilation error: | Format argument for function 'TO_DECFLOAT' needs to be a "
            + "string";
        assertAnswer(refused, "SELECT TO_DECFLOAT('12', 5)");
        assertAnswer(refused, "SELECT TO_DECFLOAT('12', 1 + 1)");
    }
}
