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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A VALUES item in a FROM item resolves the names of the relations written before it, and is then refused as no
 * constant, echoed {@code CORRELATION(...)} where a subquery reads the query around it; a name found nowhere is an
 * invalid identifier, reported ahead of it. Every case is live-verified.
 */
public class ValuesOuterNameTest extends BaseJdbcTest {

    @Override
    protected void setupTest() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE fy (id INT, x VARCHAR)");
        statement.execute("INSERT INTO fy VALUES (1, 'abc'), (2, '7')");
    }

    private void assertRefused(final String sql, final String codeAndState, final String sentence) {
        try (final Statement s = connection.createStatement()) {
            s.execute(sql);
            fail("no failure: " + sql);
        } catch (final SQLException refused) {
            assertEquals(codeAndState, refused.getErrorCode() + " " + refused.getSQLState(), sql);
            assertTrue(String.valueOf(refused.getMessage()).contains(sentence), sql + " => " + refused.getMessage());
        }
    }

    @Test
    public void aNameFoundNowhereIsRefusedAheadOfAnOuterColumn() {
        assertRefused("SELECT * FROM fy, LATERAL (SELECT * FROM VALUES (fy.id), (zz))", "904 42000",
            "error line 1 at position 58\ninvalid identifier 'ZZ'");
    }

    @Test
    public void aColumnOfAnEarlierRelationIsNoConstant() throws SQLException {
        assertRefused("SELECT * FROM fy, (VALUES (1), (fy.id))", "2014 22000",
            "Invalid expression [FY.ID] in VALUES clause");
        assertRefused("SELECT * FROM fy, LATERAL (VALUES (fy.id))", "2014 22000",
            "Invalid expression [FY.ID] in VALUES clause");
        assertRefused("SELECT * FROM fy, LATERAL (VALUES (fy.id + 1))", "2014 22000",
            "Invalid expression [FY.ID + 1] in VALUES clause");
        assertRefused("SELECT * FROM fy, LATERAL (VALUES (fy.x::INT))", "2014 22000",
            "Invalid expression [TO_NUMBER(FY.X)] in VALUES clause");
        assertRefused("SELECT * FROM fy, LATERAL (VALUES (fy.x || 'a'))", "2014 22000",
            "Invalid expression [FY.X || 'a'] in VALUES clause");
        assertRefused("SELECT * FROM fy, LATERAL (VALUES (fy.id), (zz))", "904 42000",
            "error line 1 at position 44\ninvalid identifier 'ZZ'");
        statement.execute("CREATE OR REPLACE TABLE fe (id INT, x VARCHAR)");
        assertRefused("SELECT * FROM fe, LATERAL (VALUES (fe.id))", "2014 22000",
            "Invalid expression [FE.ID] in VALUES clause");
        assertRefused("SELECT * FROM fe, (VALUES (fe.id))", "2014 22000",
            "Invalid expression [FE.ID] in VALUES clause");
    }

    @Test
    public void aSubqueryReadingTheQueryAroundItEchoesACorrelation() throws SQLException {
        assertRefused("SELECT * FROM fy, LATERAL (SELECT * FROM VALUES (fy.id), (2))", "2014 22000",
            "Invalid expression [CORRELATION(FY.ID)] in VALUES clause");
        assertRefused("SELECT * FROM fy, LATERAL (SELECT * FROM VALUES (fy.id * 10), (fy.id * 100))", "2014 22000",
            "Invalid expression [CORRELATION(FY.ID) * 10] in VALUES clause");
        assertRefused("SELECT (SELECT $1 FROM VALUES (f.id)) FROM fy f", "2014 22000",
            "Invalid expression [CORRELATION(F.ID)] in VALUES clause");
        statement.execute("CREATE OR REPLACE TABLE fe (id INT, x VARCHAR)");
        assertRefused("SELECT * FROM fe, LATERAL (SELECT * FROM VALUES (fe.id), (2))", "2014 22000",
            "Invalid expression [CORRELATION(FE.ID)] in VALUES clause");
    }

    @Test
    public void aLateralClauseOfConstantsIsReadForEachRow() throws SQLException {
        try (final Statement s = connection.createStatement();
             final ResultSet rows = s.executeQuery("SELECT * FROM fy, LATERAL (VALUES (1), (2)) ORDER BY 1, 3")) {
            int count = 0;
            while (rows.next()) {
                count++;
            }
            assertEquals(4, count);
        }
    }
}
