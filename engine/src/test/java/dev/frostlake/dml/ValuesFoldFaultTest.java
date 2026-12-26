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

package dev.frostlake.dml;

import dev.frostlake.BaseJdbcTest;

import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A VALUES item is folded to its constant while the statement compiles, so a data exception computing it refuses the
 * item, 2014 / 22000 {@code Invalid expression [...] in VALUES clause}, in an INSERT's VALUES and in a FROM's alike;
 * a value that computes but does not fit its column is still the row's DML failure. Every case is live-verified.
 */
public class ValuesFoldFaultTest extends BaseJdbcTest {

    @Override
    protected void setupTest() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE vff (f FLOAT, n NUMBER(38,0), s VARCHAR, d DATE, b BOOLEAN)");
    }

    /** Each statement fails as {@code "code state"} with the sentence beside it. */
    private void assertRefusals(final String[][] cases) throws SQLException {
        for (final String[] failing : cases) {
            try (final Statement s = connection.createStatement()) {
                s.execute(failing[0]);
                fail("no failure: " + failing[0]);
            } catch (final SQLException refused) {
                assertEquals(failing[1], refused.getErrorCode() + " " + refused.getSQLState(), failing[0]);
                assertTrue(String.valueOf(refused.getMessage()).contains(failing[2]),
                    failing[0] + " => " + refused.getMessage());
            }
        }
    }

    @Test
    public void anItemOutOfItsNumbersRangeIsRefused() throws SQLException {
        assertRefusals(new String[][] {
            {"INSERT INTO vff (f) VALUES (1e308::NUMBER(38,0))", "2014 22000",
                "Invalid expression [CAST(1.0E308 AS NUMBER(38,0))] in VALUES clause"},
            {"INSERT INTO vff (n) VALUES (CAST(1e308 AS NUMBER(38,0)))", "2014 22000",
                "Invalid expression [CAST(1.0E308 AS NUMBER(38,0))] in VALUES clause"},
            {"INSERT INTO vff (f) VALUES (-1e308::NUMBER(38,0))", "2014 22000",
                "Invalid expression [NEGATE(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause"},
            {"INSERT INTO vff (f) VALUES (1e308::INT + 1)", "2014 22000",
                "Invalid expression [(CAST(1.0E308 AS NUMBER(38,0))) + 1] in VALUES clause"},
            {"INSERT INTO vff (f) VALUES (123456::NUMBER(3,0))", "2014 22000",
                "Invalid expression [CAST(123456 AS NUMBER(3,0))] in VALUES clause"},
            {"INSERT INTO vff (f) VALUES (1), (1e308::NUMBER(38,0))", "2014 22000",
                "Invalid expression [CAST(1.0E308 AS NUMBER(38,0))] in VALUES clause"},
            {"INSERT INTO vff (s) VALUES (TO_CHAR(1e308::NUMBER(38,0)))", "2014 22000",
                "Invalid expression [CAST(CAST(1.0E308 AS NUMBER(38,0)) AS VARCHAR(134217728))] in VALUES clause"},
            {"SELECT * FROM VALUES (1e308::NUMBER(38,0))", "2014 22000",
                "Invalid expression [CAST(1.0E308 AS NUMBER(38,0))] in VALUES clause"},
            {"SELECT $1 FROM VALUES (1), (123456::NUMBER(3,0))", "2014 22000",
                "Invalid expression [CAST(123456 AS NUMBER(3,0))] in VALUES clause"},
        });
    }

    @Test
    public void anItemOfAnUnreadableTextIsRefused() throws SQLException {
        assertRefusals(new String[][] {
            {"INSERT INTO vff (f) VALUES ('abc'::INT)", "2014 22000",
                "Invalid expression [TO_NUMBER('abc')] in VALUES clause"},
            {"INSERT INTO vff (n) VALUES ('abc'::NUMBER(10,2))", "2014 22000",
                "Invalid expression [TO_NUMBER('abc', 10, 2)] in VALUES clause"},
            {"INSERT INTO vff (n) VALUES (ABS('abc'::INT))", "2014 22000",
                "Invalid expression [ABS(TO_NUMBER('abc'))] in VALUES clause"},
            {"INSERT INTO vff (s) VALUES (TO_VARCHAR('abc'::INT))", "2014 22000",
                "Invalid expression [CAST(TO_NUMBER('abc') AS VARCHAR(134217728))] in VALUES clause"},
            {"INSERT INTO vff (d) VALUES ('abc'::DATE)", "2014 22000",
                "Invalid expression [CAST('abc' AS DATE)] in VALUES clause"},
            {"INSERT INTO vff (d) VALUES (TO_DATE('x'))", "2014 22000",
                "Invalid expression [CAST('x' AS DATE)] in VALUES clause"},
            {"INSERT INTO vff (s) VALUES (TO_TIMESTAMP('x'))", "2014 22000",
                "Invalid expression [CAST('x' AS TIMESTAMP_NTZ(9))] in VALUES clause"},
            {"INSERT INTO vff (b) VALUES ('x'::BOOLEAN)", "2014 22000",
                "Invalid expression [CAST('x' AS BOOLEAN)] in VALUES clause"},
            {"INSERT INTO vff (s) VALUES (HEX_DECODE_STRING('zz'))", "2014 22000",
                "Invalid expression [HEX_DECODE_STRING('zz')] in VALUES clause"},
            {"SELECT $1 FROM VALUES ('abc'::INT)", "2014 22000",
                "Invalid expression [TO_NUMBER('abc')] in VALUES clause"},
        });
    }

    @Test
    public void aValueItsColumnCannotTakeIsTheRowsFailure() throws SQLException {
        assertRefusals(new String[][] {
            {"INSERT INTO vff (n) VALUES ('abc')", "100038 22018",
                "DML operation to table VFF failed on column N with error: Numeric value 'abc' is not recognized"},
            {"INSERT INTO vff (n) VALUES (1), ('abc')", "100038 22018",
                "DML operation to table VFF failed on column N with error: Numeric value 'abc' is not recognized"},
            {"SELECT 1e308::NUMBER(38,0)", "100046 22003", "Number out of representable range"},
        });
        try (final Statement s = connection.createStatement()) {
            s.execute("INSERT INTO vff (f, n) VALUES (1e38::NUMBER(38,0), TRY_TO_NUMBER('abc'))");
        }
    }

    @Test
    public void aRoundingCallOverAnItemOutOfRangeIsRefused() throws SQLException {
        assertRefusals(new String[][] {
            {"INSERT INTO vff (n) VALUES (CEIL(1e308::NUMBER(38,0)))", "2014 22000",
                "Invalid expression [CEIL(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause"},
            {"SELECT $1 FROM VALUES (CEIL(1e308::NUMBER(38,0)))", "2014 22000",
                "Invalid expression [CEIL(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause"},
            {"SELECT $1 FROM VALUES (FLOOR(1e308::NUMBER(38,0)))", "2014 22000",
                "Invalid expression [FLOOR(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause"},
            {"SELECT $1 FROM VALUES (ROUND(1e308::NUMBER(38,0)))", "2014 22000",
                "Invalid expression [ROUND(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause"},
            {"SELECT $1 FROM VALUES (TRUNC(1e308::NUMBER(38,0)))", "2014 22000",
                "Invalid expression [TRUNC(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause"},
            {"SELECT $1 FROM VALUES (ROUND(1e308::NUMBER(38,0), 2))", "2014 22000",
                "Invalid expression [ROUND(CAST(1.0E308 AS NUMBER(38,0)), 2)] in VALUES clause"},
            {"SELECT $1 FROM VALUES (CEIL(1e308))", "2014 22000", "Invalid expression [CEIL(1.0E308)] in VALUES clause"},
            {"SELECT $1 FROM VALUES (CEIL(1.5::NUMBER(10,2)))", "2014 22000",
                "Invalid expression [CEIL(1.5)] in VALUES clause"},
            {"SELECT $1 FROM VALUES (CEIL(12.345::NUMBER(10,1)))", "2014 22000",
                "Invalid expression [CEIL(12.3)] in VALUES clause"},
            {"SELECT $1 FROM VALUES (CEIL(-1.5::NUMBER(10,2)))", "2014 22000",
                "Invalid expression [CEIL(-1.5)] in VALUES clause"},
            {"SELECT $1 FROM VALUES (CEIL('abc'::NUMBER(10,2)))", "2014 22000",
                "Invalid expression [CEIL(TO_NUMBER('abc', 10, 2))] in VALUES clause"},
            {"INSERT INTO vff (n) VALUES (ROUND('abc'::INT))", "2014 22000",
                "Invalid expression [ROUND(TO_NUMBER('abc'))] in VALUES clause"},
        });
    }

    @Test
    public void aConstantSubqueryItemFoldsAsItsItem() throws SQLException {
        assertRefusals(new String[][] {
            {"INSERT INTO vff (n) VALUES ((SELECT 'abc'::INT))", "2014 22000",
                "Invalid expression [TO_NUMBER('abc')] in VALUES clause"},
            {"SELECT $1 FROM VALUES ((SELECT 'abc'::INT))", "2014 22000",
                "Invalid expression [TO_NUMBER('abc')] in VALUES clause"},
        });
    }

    @Test
    public void aValuePastThirtyEightDigitsDoesNotFold() throws SQLException {
        assertRefusals(new String[][] {
            {"INSERT INTO vff (n) VALUES (99999999999999999999999999999999999999 + 1)", "2014 22000",
                "Invalid expression [99999999999999999999999999999999999999 + 1] in VALUES clause"},
            {"INSERT INTO vff (n) VALUES (99999999999999999999999999999999999999 * 10)", "2014 22000",
                "Invalid expression [99999999999999999999999999999999999999 * 10] in VALUES clause"},
            {"SELECT $1 FROM VALUES (99999999999999999999999999999999999999 + 1)", "2014 22000",
                "Invalid expression [99999999999999999999999999999999999999 + 1] in VALUES clause"},
            {"SELECT $1 FROM VALUES (-99999999999999999999999999999999999999 - 1)", "2014 22000",
                "Invalid expression [-99999999999999999999999999999999999999 - 1] in VALUES clause"},
        });
    }

    @Test
    public void aLaterRowOfAnotherTypeIsRefusedBeforeAnyItemFolds() throws SQLException {
        assertRefusals(new String[][] {
            {"SELECT $1 FROM VALUES (1), ('abc'::DATE)", "2013 22000", "Invalid data type [DATE] in VALUES clause"},
        });
    }

    @Test
    public void aNullOperandFoldsTheOperationBeforeItsOtherOperand() throws SQLException {
        try (final Statement s = connection.createStatement()) {
            s.execute("INSERT INTO vff (n) VALUES (NULL + 'abc'::INT)");
            s.execute("INSERT INTO vff (n) VALUES (NULL * 'abc'::INT)");
            final String[] items = {"NULL + 'abc'::INT", "NULL * 'abc'::INT", "NULL / 'abc'::INT", "NULL - 'abc'::INT",
                "NULL % 'abc'::INT", "NULL || 'abc'::INT", "CAST(NULL + 'abc'::INT AS VARCHAR)",
                "(NULL + 1) * 'abc'::INT", "NULL::INT + 'abc'::INT", "'abc'::INT + NULL", "-(NULL + 'abc'::INT)",
                "NULL || 'x'::DATE"};
            for (final String item : items) {
                try (final ResultSet rows = s.executeQuery("SELECT $1 FROM VALUES (" + item + ")")) {
                    assertTrue(rows.next(), item);
                    assertNull(rows.getObject(1), item);
                }
            }
        }
    }

    @Test
    public void repeatIsRefusedWhateverItsCount() throws SQLException {
        assertRefusals(new String[][] {
            {"SELECT $1 FROM VALUES (REPEAT('a', -1))", "2014 22000",
                "Invalid expression [LPAD('', CAST(-1 * (CAST(LENGTH('a') AS NUMBER(18,0))) AS NUMBER(19,0)), 'a')]"
                    + " in VALUES clause"},
            {"INSERT INTO vff (s) VALUES (REPEAT('xyz', -3))", "2014 22000",
                "Invalid expression [LPAD('', CAST(-3 * (CAST(LENGTH('xyz') AS NUMBER(18,0))) AS NUMBER(19,0)),"
                    + " 'xyz')] in VALUES clause"},
            {"SELECT $1 FROM VALUES (REPEAT('a', 2))", "2014 22000",
                "Invalid expression [LPAD('', CAST(2 * (CAST(LENGTH('a') AS NUMBER(18,0))) AS NUMBER(19,0)), 'a')]"
                    + " in VALUES clause"},
            {"SELECT $1 FROM VALUES (REPEAT('a', 0))", "2014 22000",
                "Invalid expression [LPAD('', 0, 'a')] in VALUES clause"},
            {"SELECT $1 FROM VALUES (REPEAT('a', -1 + 0))", "2014 22000",
                "Invalid expression [LPAD('', CAST(-1 * (CAST(LENGTH('a') AS NUMBER(18,0))) AS NUMBER(20,0)), 'a')]"
                    + " in VALUES clause"},
            {"SELECT $1 FROM VALUES (REPEAT('a', '2'))", "2014 22000",
                "Invalid expression [LPAD('', CAST(2 * (CAST(LENGTH('a') AS NUMBER(18,0))) AS NUMBER(36,0)), 'a')]"
                    + " in VALUES clause"},
        });
        try (final Statement s = connection.createStatement();
             final ResultSet rows = s.executeQuery("SELECT REPEAT('a', -1), $1 FROM VALUES (REPEAT(NULL, 2))")) {
            assertTrue(rows.next());
            assertEquals("", rows.getString(1));
            assertNull(rows.getObject(2));
        }
    }
}
