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
 * A division whose dividend is a cast of a NUMBER(d,0) to exactly NUMBER(d+6,6) beside a whole divisor is the
 * division of the whole numbers, measured against the account: {@code CAST(1 AS NUMBER(7,6)) / 2} is 0.500000, a
 * NUMBER(7,6), over constants and columns alike and for DIV0 and DIV0NULL, while any other width, a cast of a cast,
 * of a text or of a scaled number, and a divisor with a scale keep the ordinary quotient type. TO_NUMBER of a whole
 * number to NUMBER(d+6,6) is that cast. A text operand reads as the plan reads it: a literal with a blank about it at
 * NUMBER(18,5) in DIV0 as under the operator, and a derived table's column projecting a text literal as the literal
 * itself. A dividend converting a literal to another NUMBER beside a divisor of a scale past 32 is refused: its
 * intermediate NUMBER(2s+7, s+6) holds no value.
 */
public class WholeDividendDivisionTest extends MeasuredCellsTestSupport {

    @Test
    public void constantDividends() {
        assertCells(new String[][] {
            {"SELECT CAST(1 AS NUMBER(7,6)) / 2, SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / 2)",
                "0.500000|NUMBER(7,6)[SB4]"},
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / 3), CAST(1 AS NUMBER(7,6)) / 3",
                "NUMBER(7,6)[SB4]|0.333333"},
            {"SELECT CAST(2 AS NUMBER(7,6)) / 3, CAST(-2 AS NUMBER(7,6)) / 3, CAST(2 AS NUMBER(8,6)) / 3",
                "0.666667|-0.666667|0.666666666667"},
            {"SELECT SYSTEM$TYPEOF(CAST(12 AS NUMBER(8,6)) / 2), SYSTEM$TYPEOF(CAST(1 AS NUMBER(8,6)) / 2)",
                "NUMBER(8,6)[SB4]|NUMBER(14,12)[SB8]"},
            {"SELECT SYSTEM$TYPEOF(CAST(12345 AS NUMBER(11,6)) / 7), CAST(12345 AS NUMBER(11,6)) / 7",
                "NUMBER(11,6)[SB8]|1763.571429"},
            {"SELECT CAST(1234567 AS NUMBER(13,6)) / 7, CAST(5 AS NUMBER(7,6)) / 1000000000",
                "176366.714286|0.000000"},
            {"SELECT SYSTEM$TYPEOF(1::NUMBER(7,6) / 2), SYSTEM$TYPEOF(CAST(1.0 AS NUMBER(7,6)) / 2.0)",
                "NUMBER(7,6)[SB4]|NUMBER(7,6)[SB4]"},
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS DECIMAL(7,6)) / CAST(2 AS NUMBER(5,0)))", "NUMBER(7,6)[SB4]"},
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / 2 + 0), CAST(1 AS NUMBER(7,6)) / 2 / 2",
                "NUMBER(9,6)[SB4]|0.250000000000"},
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / NULL)", "NUMBER(7,6)[SB1]"},
        });
    }

    @Test
    public void conversionFunctionDividends() {
        assertCells(new String[][] {
            {"SELECT SYSTEM$TYPEOF(TO_NUMBER(1, 7, 6) / 2), TO_NUMBER(1,7,6) / 2", "NUMBER(7,6)[SB4]|0.500000"},
            {"SELECT SYSTEM$TYPEOF(TO_DECIMAL(1, 7, 6) / 2), SYSTEM$TYPEOF(TO_NUMERIC(1, 7, 6) / 2), "
                + "TO_DECIMAL(2, 7, 6) / 3", "NUMBER(7,6)[SB4]|NUMBER(7,6)[SB4]|0.666667"},
            {"SELECT SYSTEM$TYPEOF(TO_NUMBER(1, 8, 6) / 2), SYSTEM$TYPEOF(TO_NUMBER('1', 7, 6) / 2), "
                + "SYSTEM$TYPEOF(DIV0(TO_NUMBER(1, 7, 6), 2))", "NUMBER(14,12)[SB8]|NUMBER(13,12)[SB8]|NUMBER(7,6)[SB4]"},
        });
    }

    @Test
    public void aConvertedLiteralBesideAWideScaleDivisorIsRefused() {
        engine.execute("CREATE OR REPLACE TABLE tz (a NUMBER(38,0), b NUMBER(1,0), d NUMBER(38,37))");
        engine.execute("INSERT INTO tz VALUES (7, 7, 0.3)");
        assertCells(new String[][] {
            {"SELECT 7::NUMBER(38,5) / 3::NUMBER(38,37)", intermediate(81, 43)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,0) / 3::NUMBER(38,33))", intermediate(73, 39)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(2,0) / 3::NUMBER(38,35))", intermediate(77, 41)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,30) / 3::NUMBER(38,36))", intermediate(79, 42)},
            {"SELECT SYSTEM$TYPEOF(7::INT / 3::NUMBER(38,35))", intermediate(77, 41)},
            {"SELECT SYSTEM$TYPEOF(TO_NUMBER(7, 38, 0) / 3::NUMBER(38,35))", intermediate(77, 41)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,0) / d) FROM tz", intermediate(81, 43)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,0) / 0.000000000000000000000000000000000003)", intermediate(79, 42)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,0) / NULL::NUMBER(38,35))", intermediate(77, 41)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,0) / 3::NUMBER(38,35) + 1)", intermediate(77, 41)},
            {"SELECT 1 FROM tz WHERE 7::NUMBER(38,0) / 3::NUMBER(38,35) > 0", intermediate(77, 41)},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,5) / 3::NUMBER(38,37)) FROM (SELECT 1) WHERE 1 = 0",
                intermediate(81, 43)},
            {"SELECT SYSTEM$TYPEOF(SCALED_ROUND_INT_DIVIDE(7::NUMBER(38,5), 3::NUMBER(38,34)))", intermediate(75, 40)},
            {"SELECT SYSTEM$TYPEOF(DIV0(7::NUMBER(38,5), 3::NUMBER(38,37)))", intermediate(81, 43)},
            {"SELECT SYSTEM$TYPEOF(DIV0NULL(7::NUMBER(38,0), 3::NUMBER(38,37)))", intermediate(81, 43)},
        });
    }

    @Test
    public void otherDividendsBesideAWideScaleDivisorDivide() {
        engine.execute("CREATE OR REPLACE TABLE tz (a NUMBER(38,0), b NUMBER(1,0), d NUMBER(38,37))");
        engine.execute("INSERT INTO tz VALUES (7, 7, 0.3)");
        assertCells(new String[][] {
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,5) / 3::NUMBER(38,32))", "NUMBER(38,11)[SB16]"},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,30) / 3::NUMBER(38,30))", "NUMBER(38,30)[SB16]"},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(1,0) / 3::NUMBER(38,37))", "NUMBER(38,6)[SB16]"},
            {"SELECT SYSTEM$TYPEOF(7 / 3::NUMBER(38,35)), SYSTEM$TYPEOF((7) / 3::NUMBER(38,35))",
                "NUMBER(38,6)[SB16]|NUMBER(38,6)[SB16]"},
            {"SELECT SYSTEM$TYPEOF(a / 3::NUMBER(38,35)), SYSTEM$TYPEOF(a::NUMBER(38,0) / 3::NUMBER(38,35)), "
                + "SYSTEM$TYPEOF(a / d), SYSTEM$TYPEOF(7 / d) FROM tz",
                "NUMBER(38,6)[SB16]|NUMBER(38,6)[SB16]|NUMBER(38,6)[SB16]|NUMBER(38,6)[SB16]"},
            {"SELECT SYSTEM$TYPEOF((7::NUMBER(38,0) + 0) / 3::NUMBER(38,35)), "
                + "SYSTEM$TYPEOF(-7::NUMBER(38,0) / 3::NUMBER(38,35))", "NUMBER(38,6)[SB16]|NUMBER(38,6)[SB16]"},
            {"SELECT SYSTEM$TYPEOF(7::NUMBER(38,0) % 3::NUMBER(38,37)), "
                + "SYSTEM$TYPEOF(7::NUMBER(38,0) * 3::NUMBER(38,37))", "NUMBER(38,37)[SB16]|NUMBER(38,37)[SB16]"},
            {"SELECT 7::NUMBER(38,0) / 3::NUMBER(38,32), 7::NUMBER(1,0) / 3::NUMBER(38,37)", "2.333333|2.333333"},
        });
    }

    private static String intermediate(final int precision, final int scale) {
        return "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(" + precision + "," + scale
            + ").";
    }

    @Test
    public void textOperandsReadAsThePlanReadsThem() {
        assertCells(new String[][] {
            {"SELECT SCALED_ROUND_INT_DIVIDE(' 5 ', 1) r, ' 5 ' / 1 r2, DIV0(' 5 ', 1) r3",
                "5.00000000000|5.00000000000|5.00000000000"},
            {"SELECT '7.25' / 1, SYSTEM$TYPEOF('7.25' / 1)", "7.25000000|NUMBER(24,8)[SB4]"},
            {"SELECT SYSTEM$TYPEOF(s * 2) FROM (SELECT '12' s)", "NUMBER(19,0)[SB16]"},
            {"SELECT SYSTEM$TYPEOF(s * 2), s * 2 FROM (SELECT '12.5' s)", "NUMBER(19,1)[SB16]|25.0"},
            {"SELECT SYSTEM$TYPEOF(s * 2), s * 2 FROM (SELECT '1.50' s)", "NUMBER(19,1)[SB16]|3.0"},
            {"SELECT SYSTEM$TYPEOF(s * 2), s * 2 FROM (SELECT ' 12 ' s)", "NUMBER(19,5)[SB16]|24.00000"},
            {"SELECT s + 1, SYSTEM$TYPEOF(s / 5), DIV0(s, 5) FROM (SELECT '12' s)", "13|NUMBER(24,6)[SB16]|2.400000"},
            {"SELECT DIV0NULL(' 5 ', 1), DIV0(5, ' 2 '), SYSTEM$TYPEOF(DIV0(5, ' 2 '))",
                "5.00000000000|2.500000|NUMBER(12,6)[SB8]"},
            {"SELECT SYSTEM$TYPEOF('12' * 2), SYSTEM$TYPEOF(TO_NUMBER('12', 18, 5) * 2)",
                "NUMBER(19,0)[SB1]|NUMBER(19,5)[SB4]"},
        });
    }

    @Test
    public void ordinaryQuotients() {
        assertCells(new String[][] {
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS NUMBER(5,4)) / 2), SYSTEM$TYPEOF(CAST(1 AS NUMBER(8,7)) / 2)",
                "NUMBER(11,10)[SB8]|NUMBER(13,12)[SB8]"},
            {"SELECT SYSTEM$TYPEOF(CAST(0.5 AS NUMBER(7,6)) / 2), SYSTEM$TYPEOF(CAST(1.5 AS NUMBER(7,6)) / 2)",
                "NUMBER(13,12)[SB8]|NUMBER(13,12)[SB8]"},
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / CAST(2 AS NUMBER(3,1))), "
                + "SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / CAST(2 AS NUMBER(7,6)))",
                "NUMBER(14,12)[SB8]|NUMBER(19,12)[SB8]"},
            {"SELECT SYSTEM$TYPEOF(CAST(CAST(1 AS NUMBER(7,6)) AS NUMBER(7,6)) / 2), "
                + "SYSTEM$TYPEOF(CAST('1' AS NUMBER(7,6)) / 2), SYSTEM$TYPEOF(CAST(1+0 AS NUMBER(7,6)) / 2)",
                "NUMBER(13,12)[SB8]|NUMBER(13,12)[SB8]|NUMBER(13,12)[SB8]"},
            {"SELECT 2 / CAST(1 AS NUMBER(7,6)), CAST(1 AS NUMBER(7,6)) * 2", "2.000000|2.000000"},
        });
    }

    @Test
    public void columnsAndFunctions() {
        engine.execute("CREATE OR REPLACE TABLE wd (a NUMBER(38,0), b NUMBER(5,0), c NUMBER(7,6))");
        engine.execute("INSERT INTO wd VALUES (2, 3, 1)");
        assertCells(new String[][] {
            {"SELECT SYSTEM$TYPEOF(CAST(1 AS NUMBER(7,6)) / a), CAST(1 AS NUMBER(7,6)) / a FROM wd",
                "NUMBER(7,6)[SB4]|0.500000"},
            {"SELECT SYSTEM$TYPEOF(CAST(b AS NUMBER(11,6)) / 2), CAST(b AS NUMBER(11,6)) / a FROM wd",
                "NUMBER(11,6)[SB4]|1.500000"},
            {"SELECT SYSTEM$TYPEOF(CAST(b AS NUMBER(12,6)) / 2), SYSTEM$TYPEOF(c / 2) FROM wd",
                "NUMBER(18,12)[SB8]|NUMBER(13,12)[SB8]"},
            {"SELECT SYSTEM$TYPEOF(DIV0(CAST(1 AS NUMBER(7,6)), 2)), DIV0NULL(CAST(2 AS NUMBER(7,6)), 3)",
                "NUMBER(7,6)[SB4]|0.666667"},
            {"SELECT DIV0NULL(CAST(2 AS NUMBER(7,6)), NULL), DIV0(CAST(2 AS NUMBER(7,6)), 0)",
                "0.000000|0.000000"},
        });
        engine.execute("CREATE OR REPLACE TABLE wdc AS SELECT CAST(1 AS NUMBER(7,6)) / 2 AS a, "
            + "CAST(1 AS NUMBER(7,2)) / 2 AS b");
        assertAnswer("A|7|6 ;; B|13|8", "SELECT column_name, numeric_precision, numeric_scale "
            + "FROM information_schema.columns WHERE table_name = 'WDC' ORDER BY 1");
    }
}
