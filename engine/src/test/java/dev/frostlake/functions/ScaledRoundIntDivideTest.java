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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SCALED_ROUND_INT_DIVIDE: exact division at the operator's scale, its operands rounded to whole numbers first. */
public class ScaledRoundIntDivideTest extends BaseDatabaseTest {

    private Object q(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        return rs.getRows().get(0).getValue(0);
    }

    private String text(final String expression) {
        return String.valueOf(q("SELECT TO_VARCHAR(" + expression + ")"));
    }

    private String typeOf(final String expression) {
        return String.valueOf(q("SELECT SYSTEM$TYPEOF(" + expression + ")"));
    }

    private void assertRefused(final String sql, final String message) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        });
        assertTrue(String.valueOf(refused.getMessage()).contains(message), refused.getMessage());
    }

    @Test
    public void dividesAtTheOperatorsScale() {
        assertEquals(new BigDecimal("2.333333"), q("SELECT SCALED_ROUND_INT_DIVIDE(7, 3)"));
        assertEquals("NUMBER(7,6)[SB4]", typeOf("SCALED_ROUND_INT_DIVIDE(7, 3)"));
        assertEquals("2.33333333", text("SCALED_ROUND_INT_DIVIDE(7::NUMBER(10,2), 3::NUMBER(5,1))"));
        assertEquals("NUMBER(17,8)[SB4]", typeOf("SCALED_ROUND_INT_DIVIDE(7::NUMBER(10,2), 3::NUMBER(5,1))"));
        assertEquals("2.333333333333", text("SCALED_ROUND_INT_DIVIDE(7::NUMBER(38,10), 3)"));
        assertEquals("NUMBER(38,12)[SB8]", typeOf("SCALED_ROUND_INT_DIVIDE(7::NUMBER(38,10), 3)"));
        assertEquals("3.7500000", text("SCALED_ROUND_INT_DIVIDE(7.5, 2)"));
    }

    @Test
    public void roundsHalfAwayFromZero() {
        assertEquals("0.000001", text("SCALED_ROUND_INT_DIVIDE(1, 2000000)"));
        assertEquals("-0.000001", text("SCALED_ROUND_INT_DIVIDE(-1, 2000000)"));
        assertEquals("-2.666667", text("SCALED_ROUND_INT_DIVIDE(-8, 3)"));
        assertEquals("-1.666667", text("SCALED_ROUND_INT_DIVIDE(5, -3)"));
    }

    @Test
    public void floatVariantAndDecfloatOperandsAreWholeNumbers() {
        assertEquals("2.666667", text("SCALED_ROUND_INT_DIVIDE(7.9::FLOAT, 3)"));
        assertEquals("8.000000", text("SCALED_ROUND_INT_DIVIDE(7.5::FLOAT, 1)"));
        assertEquals("2.333333", text("SCALED_ROUND_INT_DIVIDE(7, 2.5::FLOAT)"));
        assertEquals("NUMBER(24,6)[SB4]", typeOf("SCALED_ROUND_INT_DIVIDE(7.0::FLOAT, 3)"));
        assertEquals("NUMBER(7,6)[SB4]", typeOf("SCALED_ROUND_INT_DIVIDE(7, 2.5::FLOAT)"));
        assertEquals("7.000000", text("SCALED_ROUND_INT_DIVIDE(PARSE_JSON('7.25'), 1)"));
        assertEquals("-8.000000", text("SCALED_ROUND_INT_DIVIDE(PARSE_JSON('-7.5'), 1)"));
        assertEquals("0.500000", text("SCALED_ROUND_INT_DIVIDE(PARSE_JSON('true'), 2)"));
        assertEquals("3.500000", text("SCALED_ROUND_INT_DIVIDE(PARSE_JSON('\"7\"'), 2)"));
        assertEquals("-8.000000", text("SCALED_ROUND_INT_DIVIDE(-7.5::DECFLOAT, 1)"));
        assertEquals("NUMBER(24,6)", typeOf("SCALED_ROUND_INT_DIVIDE(TO_DECFLOAT(7), 3)").replaceAll("\\[.*", ""));
    }

    @Test
    public void textsReadAsTheNumbersTheySpell() {
        assertEquals("NUMBER(24,6)[SB4]", typeOf("SCALED_ROUND_INT_DIVIDE('7', 3)"));
        assertEquals("7.25000000", text("SCALED_ROUND_INT_DIVIDE('7.25', 1)"));
        assertEquals("5.00000000000", text("SCALED_ROUND_INT_DIVIDE(' 5 ', 1)"));
        assertEquals("3.500000", text("SCALED_ROUND_INT_DIVIDE('7', '2')"));
        assertEquals("NUMBER(7,6)[SB4]", typeOf("SCALED_ROUND_INT_DIVIDE(7, '2')"));
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE('a', 1)", "Numeric value 'a' is not recognized");
    }

    @Test
    public void columnsTypeAsTheOperatorDoes() {
        engine.executeUpdate("CREATE TABLE tt (s VARCHAR, f FLOAT, n NUMBER(10,2), i INT)");
        engine.executeUpdate("INSERT INTO tt SELECT '7.25', 7.5, 7.25, 7");
        assertEquals(new BigDecimal("3.62500000000"), q("SELECT SCALED_ROUND_INT_DIVIDE(s, 2) FROM tt"));
        assertEquals("NUMBER(24,11)[SB16]", q("SELECT SYSTEM$TYPEOF(SCALED_ROUND_INT_DIVIDE(s, 2)) FROM tt"));
        assertEquals(new BigDecimal("4.000000"), q("SELECT SCALED_ROUND_INT_DIVIDE(f, 2) FROM tt"));
        assertEquals("NUMBER(24,6)[SB16]", q("SELECT SYSTEM$TYPEOF(SCALED_ROUND_INT_DIVIDE(f, 2)) FROM tt"));
        assertEquals(new BigDecimal("1.03571429"), q("SELECT SCALED_ROUND_INT_DIVIDE(n, i) FROM tt"));
        assertEquals("NUMBER(16,8)[SB4]", q("SELECT SYSTEM$TYPEOF(SCALED_ROUND_INT_DIVIDE(n, i)) FROM tt"));
        assertEquals("NUMBER(38,6)[SB16]", q("SELECT SYSTEM$TYPEOF(SCALED_ROUND_INT_DIVIDE(i, f)) FROM tt"));
    }

    @Test
    public void nullOperandsAreNull() {
        assertNull(q("SELECT SCALED_ROUND_INT_DIVIDE(NULL, 3)"));
        assertNull(q("SELECT SCALED_ROUND_INT_DIVIDE(3, NULL)"));
        assertEquals("NUMBER(24,6)[SB1]", typeOf("SCALED_ROUND_INT_DIVIDE(NULL, 3)"));
        assertEquals("NUMBER(7,6)[SB1]", typeOf("SCALED_ROUND_INT_DIVIDE(3, NULL)"));
    }

    @Test
    public void zeroDivisorIsRefused() {
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(1, 0)", "Division by zero");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(0, 0)", "Division by zero");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(1.0, 0)", "Division by zero");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(7, 0.4::FLOAT)", "Division by zero");
    }

    @Test
    public void outOfRangeOperandsAndQuotientsAreRefused() {
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(1e300::FLOAT, 1)",
            "Number out of representable range: type FIXED[SB8](18,0){not null}, value 1e+300");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(PARSE_JSON('1e20'), 1)",
            "Number out of representable range: type FIXED, value 1e+20");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(99999999999999999999999999999999999999, 1)",
            "Number out of representable range: type FIXED[SB16](38,6){not null}, value 1e+38");
    }

    @Test
    public void thirdArgumentIsNotUsed() {
        assertEquals(new BigDecimal("2.333333"), q("SELECT SCALED_ROUND_INT_DIVIDE(7, 3, 2)"));
        assertEquals(new BigDecimal("2.333333"), q("SELECT SCALED_ROUND_INT_DIVIDE(7, 3, 'x')"));
        assertEquals(new BigDecimal("2.333333"), q("SELECT SCALED_ROUND_INT_DIVIDE(7, 3, NULL)"));
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(1, 0, 5)", "Division by zero");
    }

    @Test
    public void argumentCountsAndTypesAreRefused() {
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(7)",
            "not enough arguments for function [SCALED_ROUND_INT_DIVIDE(7)], expected 2, got 1");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(7, 3, 1, 1)",
            "too many arguments for function [SCALED_ROUND_INT_DIVIDE(7, 3, 1, 1)] expected 3, got 4");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(TRUE, 1)",
            "Invalid argument types for function 'SCALED_ROUND_INT_DIVIDE': (BOOLEAN, NUMBER(1,0))");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(TO_DATE('2020-01-01'), 3)",
            "Invalid argument types for function 'SCALED_ROUND_INT_DIVIDE': (DATE, NUMBER(1,0))");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(7, 3, TO_DATE('2020-01-01'))",
            "Invalid argument types for function 'SCALED_ROUND_INT_DIVIDE': (NUMBER(1,0), NUMBER(1,0), DATE)");
        assertRefused("SELECT SCALED_ROUND_INT_DIVIDE(X'01', 1)",
            "Invalid argument types for function 'SCALED_ROUND_INT_DIVIDE': (BINARY(1), NUMBER(1,0))");
    }
}
