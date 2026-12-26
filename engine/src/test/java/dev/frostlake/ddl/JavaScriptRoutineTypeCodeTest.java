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

package dev.frostlake.ddl;

import dev.frostlake.BaseJdbcTest;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A routine's signature naming a type its language does not carry - a fixed-point NUMBER or a TIME in JavaScript, a
 * DECFLOAT in a Python procedure, in an argument or the result, of a function or a procedure - is refused with
 * 90215 / 42601, to the client's driver and to a block's handler alike (live-verified).
 */
public class JavaScriptRoutineTypeCodeTest extends BaseJdbcTest {

    /** The statement is refused with the sentence and the pair, read as {@code "code state"}. */
    private void assertRefused(final String sql, final String sentence, final String pair) throws SQLException {
        try (final Statement s = connection.createStatement()) {
            s.execute(sql);
            fail("no failure: " + sql);
        } catch (final SQLException refused) {
            assertEquals(sentence, refused.getMessage(), sql);
            assertEquals(pair, refused.getErrorCode() + " " + refused.getSQLState(), sql);
        }
    }

    @Test
    public void aTypeJavaScriptDoesNotCarryIsRefusedWithItsPair() throws SQLException {
        assertRefused("CREATE PROCEDURE j_num() RETURNS NUMBER(10,2) LANGUAGE JAVASCRIPT AS $$ return 12.5; $$",
            "Language JAVASCRIPT does not support type 'NUMBER(10,2)' for argument or return type.", "90215 42601");
        assertRefused("CREATE PROCEDURE j_arg(a NUMBER(10,2)) RETURNS FLOAT LANGUAGE JAVASCRIPT AS $$ return 1; $$",
            "Language JAVASCRIPT does not support type 'NUMBER(10,2)' for argument or return type.", "90215 42601");
        assertRefused("CREATE FUNCTION jf_num() RETURNS NUMBER(10,2) LANGUAGE JAVASCRIPT AS $$ return 12.5; $$",
            "Language JAVASCRIPT does not support type 'NUMBER(10,2)' for argument or return type.", "90215 42601");
        assertRefused("CREATE FUNCTION jf_arg(a NUMBER(10,2)) RETURNS FLOAT LANGUAGE JAVASCRIPT AS $$ return 1; $$",
            "Language JAVASCRIPT does not support type 'NUMBER(10,2)' for argument or return type.", "90215 42601");
        assertRefused("CREATE PROCEDURE j_int() RETURNS INT LANGUAGE JAVASCRIPT AS $$ return 1; $$",
            "Language JAVASCRIPT does not support type 'NUMBER(38,0)' for argument or return type.", "90215 42601");
        assertRefused("CREATE PROCEDURE j_t() RETURNS TIME LANGUAGE JAVASCRIPT AS $$ return 1; $$",
            "Language JAVASCRIPT does not support type 'TIME(9)' for argument or return type.", "90215 42601");
    }

    @Test
    public void aDecfloatPythonProcedureIsRefusedWithThePair() throws SQLException {
        assertRefused("""
            CREATE PROCEDURE p_df() RETURNS DECFLOAT LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'f' AS $$
            def f(s):
              return 1
            $$""",
            "Language PYTHON does not support type 'DECFLOAT(38)' for argument or return type.", "90215 42601");
    }

    @Test
    public void aHandlerReadsThePair() throws SQLException {
        try (final Statement s = connection.createStatement()) {
            assertTrue(s.execute("""
                EXECUTE IMMEDIATE $$BEGIN CREATE PROCEDURE j_n2() RETURNS NUMBER(10,2) LANGUAGE JAVASCRIPT \
                AS 'return 1;'; EXCEPTION WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE; END;$$"""));
            try (final ResultSet rs = s.getResultSet()) {
                assertTrue(rs.next());
                assertEquals("90215 42601", rs.getString(1));
            }
        }
    }
}
