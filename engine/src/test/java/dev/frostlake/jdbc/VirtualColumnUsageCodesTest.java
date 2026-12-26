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
 * A virtual column whose expression calls what a value of the row alone cannot compute - a non-deterministic or
 * context function, an aggregate - is refused with 11201 / 42611, in CREATE TABLE and ALTER TABLE … ADD COLUMN,
 * to the client's driver and to a block's handler alike (live-verified).
 */
public class VirtualColumnUsageCodesTest extends BaseJdbcTest {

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

    /** What a block's handler reads of the statement's refusal: its SQLCODE, SQLSTATE and SQLERRM. */
    private String handled(final String sql) throws SQLException {
        final String block = """
            EXECUTE IMMEDIATE $$
            BEGIN
              %s;
              RETURN 'none';
            EXCEPTION
              WHEN OTHER THEN RETURN SQLCODE || '|' || SQLSTATE || '|' || SQLERRM;
            END;
            $$""".formatted(sql);
        try (ResultSet rows = statement.executeQuery(block)) {
            rows.next();
            return rows.getString(1);
        }
    }

    @Test
    public void createTable() throws SQLException {
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 56\n"
            + " Invalid usage of CURRENT_TIMESTAMP non deterministic function in B virtual column definition.",
            refusal("CREATE OR REPLACE TABLE vt1 (a INT, b TIMESTAMP_LTZ AS (CURRENT_TIMESTAMP()))"));
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 50\n"
            + " Invalid usage of UUID_STRING non deterministic function in B virtual column definition.",
            refusal("CREATE OR REPLACE TABLE vt3 (a INT, b VARCHAR AS (UUID_STRING()))"));
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 50\n"
            + " Invalid usage of CURRENT_USER non deterministic function in B virtual column definition.",
            refusal("CREATE OR REPLACE TABLE vt4 (a INT, b VARCHAR AS (CURRENT_USER()))"));
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 46\n"
            + " Invalid usage of SUM aggregate function in B virtual column definition.",
            refusal("CREATE OR REPLACE TABLE vt5 (a INT, b INT AS (SUM(a)))"));
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 45\n"
            + " Invalid usage of RANDOM non deterministic function in B virtual column definition.",
            refusal("CREATE OR REPLACE TABLE w1 (a INT, b INT AS (RANDOM()))"));
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 49\n"
            + " Invalid usage of UUID_STRING non deterministic function in B virtual column definition.",
            handled("CREATE OR REPLACE TABLE hx (a INT, b VARCHAR AS (UUID_STRING()))"));
    }

    @Test
    public void alterTableAddColumn() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE vt6 (a INT)");
        statement.execute("CREATE OR REPLACE TABLE w4 (a INT)");
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 39\n"
            + " Invalid usage of RANDOM non deterministic function in B virtual column definition.",
            refusal("ALTER TABLE vt6 ADD COLUMN b FLOAT AS (RANDOM())"));
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 40\n"
            + " Invalid usage of SUM aggregate function in B virtual column definition.",
            refusal("ALTER TABLE w4 ADD COLUMN b VARCHAR AS (SUM(a))"));
    }
}
