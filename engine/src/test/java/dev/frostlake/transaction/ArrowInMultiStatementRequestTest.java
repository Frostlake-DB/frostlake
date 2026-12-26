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

package dev.frostlake.transaction;

import dev.frostlake.BaseJdbcTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A flow arrow in a request of several statements is no operator: the statements before it run, the one it follows
 * included, and the request fails at it as at a statement that begins with it (live-verified for {@code select 3;
 * select 1 ->> select 362}). A request that is one chain runs the chain.
 */
public class ArrowInMultiStatementRequestTest extends BaseJdbcTest {

    @Override
    protected void setupTest() throws SQLException {
        statement.execute("ALTER SESSION SET MULTI_STATEMENT_COUNT = 0");
    }

    @Override
    protected void teardownTest() throws SQLException {
        statement.execute("ALTER SESSION UNSET MULTI_STATEMENT_COUNT");
    }

    private String answer(final String sql) throws SQLException {
        try (final ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            return rs.getString(1);
        }
    }

    /** Sends a request that must fail at its first arrow, quoted as given at its place. */
    private void failsAtTheArrow(final String sql, final String quoted, final int position) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                statement.execute(sql);
            }
        }, sql);
        assertTrue(refused.getMessage().contains("Execution of multiple statements failed on statement \"" + quoted
            + "\" (at line 1, position " + position + ")."), refused.getMessage());
        assertTrue(refused.getMessage().contains("SQL compilation error:\n"
            + "syntax error line 1 at position 0 unexpected '->>'."), refused.getMessage());
        assertEquals(100132, refused.getErrorCode());
    }

    @Test
    public void theRequestFailsAtTheArrow() {
        failsAtTheArrow("select 3; select 1 ->> select 362", "->> select 362", 19);
        failsAtTheArrow("SELECT 1 ->> SELECT 2; SELECT 3", "->> SELECT 2", 9);
        failsAtTheArrow("SELECT 1; SELECT 2 ->> SELECT 3 ->> SELECT 4 FROM VALUES (1);",
            "->> SELECT 3 ->> SELECT 4 FROM...", 19);
    }

    @Test
    public void whatStandsBeforeTheArrowIsKept() throws SQLException {
        statement.execute("CREATE TABLE fa (x INT)");
        failsAtTheArrow("INSERT INTO fa VALUES (1); INSERT INTO fa VALUES (2) ->> SELECT 1; INSERT INTO fa VALUES (4)",
            "->> SELECT 1", 53);
        assertEquals("3", answer("SELECT SUM(x) FROM fa"));
    }

    @Test
    public void aRequestThatIsOneChainRunsIt() throws SQLException {
        assertEquals("362", answer("SELECT 1 ->> SELECT 362"));
        assertEquals("2", answer("SELECT 1 AS a ->> SELECT a + 1 FROM $1;"));
        statement.execute("BEGIN SELECT 1 ->> SELECT 2; RETURN 1; END; SELECT 5");
    }
}
