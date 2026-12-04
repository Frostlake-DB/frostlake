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

package dev.frostlake.udf;

import dev.frostlake.BaseJdbcTest;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A TIME given to a user-defined function's timestamp parameter inside a Snowflake Scripting block is refused as in a
 * query, by position and by name alike, a variable judged by its declared type: {@code incompatible types: [TIME(9)]
 * and [TIMESTAMP_NTZ(9)]}, let out of the block uncaught as an EXPRESSION_ERROR at the expression with 1010 / 42846.
 * A named call no overload takes is refused inside a block too, placed in the SELECT the expression compiles as
 * (all live-verified).
 */
public class BlockUdfNamedTimeArgumentTest extends BaseJdbcTest {

    private static final String TIME_REFUSED =
        "SQL compilation error:\nincompatible types: [TIME(9)] and [TIMESTAMP_NTZ(9)]";

    @Override
    protected void setupTest() {
        try {
            statement.execute("CREATE FUNCTION ov_e(p TIMESTAMP_NTZ) RETURNS VARCHAR AS $$ 'TNTZ' $$");
            statement.execute("CREATE FUNCTION ov_f(p TIMESTAMP_NTZ) RETURNS VARCHAR AS $$ 'TNTZ' $$");
            statement.execute("CREATE FUNCTION ov_f(p VARCHAR) RETURNS VARCHAR AS $$ 'VC' $$");
            statement.execute("CREATE FUNCTION fd(p DATE) RETURNS VARCHAR AS $$ 'D' $$");
        } catch (final SQLException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** The block is refused with the sentence and the pair, read as {@code "code state"}. */
    private void assertRefused(final String sql, final String sentence, final String pair) throws SQLException {
        try (final Statement s = connection.createStatement()) {
            s.execute(sql);
            fail("no failure: " + sql);
        } catch (final SQLException refused) {
            assertEquals(sentence, refused.getMessage(), sql);
            assertEquals(pair, refused.getErrorCode() + " " + refused.getSQLState(), sql);
        }
    }

    private void assertAnswer(final String sql, final String answer) throws SQLException {
        try (final Statement s = connection.createStatement()) {
            assertTrue(s.execute(sql), sql);
            try (final ResultSet rs = s.getResultSet()) {
                assertTrue(rs.next(), sql);
                assertEquals(answer, rs.getString(1), sql);
            }
        }
    }

    private static String uncaught(final int position, final String sentence) {
        return "Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position " + position + " : " + sentence;
    }

    @Test
    public void aTimeVariableIsRefusedByPositionAndByName() throws SQLException {
        final String declare = "EXECUTE IMMEDIATE $$DECLARE v TIME DEFAULT '10:00:00'::TIME; BEGIN RETURN ";
        assertRefused(declare + "ov_e(v); END;$$", uncaught(54, TIME_REFUSED), "1010 42846");
        assertRefused(declare + "ov_f(v); END;$$", uncaught(54, TIME_REFUSED), "1010 42846");
        assertRefused(declare + "ov_e(p => v); END;$$", uncaught(54, TIME_REFUSED), "1010 42846");
        assertRefused(declare + "ov_f(p => v); END;$$", uncaught(54, TIME_REFUSED), "1010 42846");
        assertRefused(declare + "ov_e(p => :v); END;$$", uncaught(54, TIME_REFUSED), "1010 42846");
        assertRefused(declare + "'a' || ov_e(p => v); END;$$", uncaught(54, TIME_REFUSED), "1010 42846");
        assertRefused("""
            EXECUTE IMMEDIATE $$DECLARE v TIME DEFAULT '10:00:00'::TIME; r VARCHAR; \
            BEGIN r := ov_e(p => v); RETURN r; END;$$""", uncaught(63, TIME_REFUSED), "1010 42846");
        assertRefused("EXECUTE IMMEDIATE $$BEGIN RETURN ov_e(p => '10:00:00'::TIME); END;$$",
            uncaught(13, TIME_REFUSED), "1010 42846");
    }

    @Test
    public void aHandlerReadsThePair() throws SQLException {
        assertAnswer("""
            EXECUTE IMMEDIATE $$DECLARE v TIME DEFAULT '10:00:00'::TIME; BEGIN RETURN ov_e(v); \
            EXCEPTION WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE; END;$$""", "1010 42846");
    }

    @Test
    public void namedArgumentsThatFitRun() throws SQLException {
        assertAnswer("""
            EXECUTE IMMEDIATE $$DECLARE v TIMESTAMP_NTZ DEFAULT '2020-01-01 10:00:00'; \
            BEGIN RETURN ov_e(p => v); END;$$""", "TNTZ");
        assertAnswer("EXECUTE IMMEDIATE $$DECLARE v VARCHAR DEFAULT 'x'; BEGIN RETURN ov_f(p => v); END;$$", "VC");
        assertAnswer("EXECUTE IMMEDIATE $$DECLARE v DATE DEFAULT '2020-01-01'; BEGIN RETURN ov_f(p => v); END;$$",
            "TNTZ");
        assertAnswer("""
            EXECUTE IMMEDIATE $$DECLARE v VARIANT DEFAULT TO_VARIANT(1); BEGIN RETURN fd(p => v); END;$$""", "D");
    }

    @Test
    public void aNamedCallNoOverloadTakesIsRefusedInTheBlock() throws SQLException {
        final String unmatched = "SQL compilation error: error line 1 at position %d\n"
            + "named arguments [P] do not match any signature for function FD";
        assertRefused("""
            EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN RETURN fd(p => v); END;$$""",
            uncaught(45, String.format(unmatched, 7)), "944 42601");
        assertRefused("""
            EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN RETURN 'a' || fd(p => v); END;$$""",
            uncaught(45, String.format(unmatched, 14)), "944 42601");
        assertRefused("""
            EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; r VARCHAR; \
            BEGIN r := 'a' || fd(p => v); RETURN r; END;$$""",
            uncaught(54, String.format(unmatched, 22)), "944 42601");
        assertRefused("""
            EXECUTE IMMEDIATE $$DECLARE v NUMBER(10,2) DEFAULT 1.5; BEGIN RETURN fd(p => v); END;$$""",
            uncaught(49, String.format(unmatched, 7)), "944 42601");
    }
}
