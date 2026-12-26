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

package dev.frostlake.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseJdbcTest;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A block whose OTHER handler shares its WHEN with another exception is refused with 92202 / P0000, and one whose
 * OTHER handler is not the last with 92203 / P0000, to the client's driver and to the handler of a block that runs
 * it alike (live-verified).
 */
public class OtherHandlerRefusalCodesTest extends BaseJdbcTest {

    private static final String IN_A_LIST = "BEGIN RETURN 1; EXCEPTION WHEN OTHER OR STATEMENT_ERROR THEN RETURN 2; END;";

    private static final String NOT_LAST =
        "BEGIN RETURN 1; EXCEPTION WHEN OTHER THEN RETURN 2; WHEN STATEMENT_ERROR THEN RETURN 3; END;";

    /** The code, the state and the sentence a statement is refused with. */
    private String refusal(final String sql) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                statement.execute(sql);
            }
        });
        return refused.getErrorCode() + "|" + refused.getSQLState() + "|" + refused.getMessage();
    }

    /** What the handler of a block that runs the text reads of its refusal: SQLCODE, SQLSTATE and SQLERRM. */
    private String handled(final String text) throws SQLException {
        final String block = """
            EXECUTE IMMEDIATE $$
            BEGIN
              EXECUTE IMMEDIATE '%s';
              RETURN 'none';
            EXCEPTION
              WHEN OTHER THEN RETURN SQLCODE || '|' || SQLSTATE || '|' || SQLERRM;
            END;
            $$""".formatted(text);
        try (ResultSet rows = statement.executeQuery(block)) {
            rows.next();
            return rows.getString(1);
        }
    }

    @Test
    public void otherHandlerInAList() throws SQLException {
        assertEquals("92202|P0000|SQL compilation error: error line 1 at position 62\n"
            + "The OTHER handler cannot be used in a list",
            refusal("EXECUTE IMMEDIATE $$DECLARE e1 EXCEPTION (-20001, 'x'); BEGIN RETURN 1; EXCEPTION "
                + "WHEN e1 OR OTHER THEN RETURN 2; END;$$"));
        assertEquals("92202|P0000|SQL compilation error: error line 1 at position 26\n"
            + "The OTHER handler cannot be used in a list", refusal("EXECUTE IMMEDIATE $$" + IN_A_LIST + "$$"));
        assertEquals("92202|P0000|SQL compilation error: error line 1 at position 26\n"
            + "The OTHER handler cannot be used in a list", handled(IN_A_LIST));
    }

    @Test
    public void otherHandlerNotLast() throws SQLException {
        assertEquals("92203|P0000|SQL compilation error: error line 1 at position 26\n"
            + "The OTHER handler must be the last handler", refusal("EXECUTE IMMEDIATE $$" + NOT_LAST + "$$"));
        assertEquals("92203|P0000|SQL compilation error: error line 1 at position 26\n"
            + "The OTHER handler must be the last handler", handled(NOT_LAST));
    }
}
