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

import dev.frostlake.BaseJdbcTest;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A scalar subquery of several columns is refused with 2096 / 42601 wherever it stands - a select item, an ORDER BY
 * key, a table function's argument. As a table function's argument it is placed at the argument's first parenthesis
 * when the argument is the call's only one, and at the subquery's SELECT beside other arguments (all live-verified).
 */
public class MultiColumnScalarSubqueryCodeTest extends BaseJdbcTest {

    private static final String SENTENCE = "Unsupported: Scalar subquery with multi-column SELECT clause.";

    @Override
    protected void setupTest() {
        try {
            statement.execute("CREATE TABLE o (id INT, k INT, val INT)");
            statement.execute("INSERT INTO o VALUES (1, 1, 1), (2, 2, 2)");
            statement.execute("CREATE TABLE one (k INT, val INT)");
            statement.execute("INSERT INTO one VALUES (1, 1)");
        } catch (final SQLException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** The statement is refused at the line and position given, with 2096 / 42601. */
    private void assertRefusedAt(final String sql, final int line, final int position) throws SQLException {
        try (final Statement s = connection.createStatement()) {
            s.execute(sql);
            fail("no failure: " + sql);
        } catch (final SQLException refused) {
            assertEquals("SQL compilation error: error line " + line + " at position " + position + "\n" + SENTENCE,
                refused.getMessage(), sql);
            assertEquals("2096 42601", refused.getErrorCode() + " " + refused.getSQLState(), sql);
        }
    }

    @Test
    public void aSelectItemOrAnOrderKeyCarriesThePair() throws SQLException {
        assertRefusedAt("SELECT id, (SELECT k, val FROM one) FROM o ORDER BY id", 1, 12);
        assertRefusedAt("SELECT id, (SELECT COUNT(*), MAX(val) FROM o i WHERE i.k = o.k) FROM o ORDER BY id", 1, 12);
        assertRefusedAt("SELECT id FROM o ORDER BY (SELECT k, val FROM one)", 1, 27);
    }

    @Test
    public void aTableFunctionsOnlyArgumentIsPlacedAtItsParenthesis() throws SQLException {
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => (SELECT 1, 2)))", 1, 49);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(TIMELIMIT => (SELECT 1, 2)))", 1, 50);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => ((SELECT 1, 2))))", 1, 49);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => ( SELECT 1, 2)))", 1, 49);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(\nROWCOUNT => (SELECT 1, 2)))", 2, 12);
        assertRefusedAt("SELECT * FROM TABLE(FLATTEN(INPUT => (SELECT 1, 2)))", 1, 37);
        assertRefusedAt("SELECT * FROM TABLE(FLATTEN((SELECT 1, 2)))", 1, 28);
    }

    @Test
    public void anArgumentBesideOthersIsPlacedAtItsSelect() throws SQLException {
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => (SELECT 1, 2), TIMELIMIT => 1))", 1, 50);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(TIMELIMIT => (SELECT 1, 2), ROWCOUNT => 3))", 1, 51);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3, TIMELIMIT => (SELECT 1, 2)))", 1, 66);
        assertRefusedAt("SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 2, TIMELIMIT => ( SELECT 1, 2)))", 1, 67);
    }

    @Test
    public void aHandlerReadsThePair() throws SQLException {
        try (final Statement s = connection.createStatement()) {
            assertTrue(s.execute("""
                EXECUTE IMMEDIATE $$BEGIN RETURN (SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => (SELECT 1, 2)))); \
                EXCEPTION WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE; END;$$"""));
            try (final ResultSet rs = s.getResultSet()) {
                assertTrue(rs.next());
                assertEquals("2096 42601", rs.getString(1));
            }
        }
    }
}
