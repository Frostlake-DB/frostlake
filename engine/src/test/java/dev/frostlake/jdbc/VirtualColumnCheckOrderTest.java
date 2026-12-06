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
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A CREATE TABLE virtual column that both reads a call it may not make and is not of its declared type is refused
 * for the type first (1482, at the column's name); an ALTER TABLE ... ADD COLUMN refuses the call first (11201)
 * (live-verified).
 */
public class VirtualColumnCheckOrderTest extends BaseJdbcTest {

    private String refusal(final String sql) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                statement.execute(sql);
            }
        });
        return refused.getErrorCode() + "|" + refused.getSQLState() + "|" + refused.getMessage();
    }

    @Test
    public void createTableJudgesTheTypeFirst() {
        assertEquals("1482|42601|SQL compilation error: error line 1 at position 36\n"
            + "Data type of virtual column does not match the data type of its expression for column 'B'. "
            + "Expected data type 'FLOAT', found 'NUMBER(19,0)'",
            refusal("CREATE OR REPLACE TABLE vt2 (a INT, b FLOAT AS (RANDOM()))"));
        assertEquals("1482|42601|SQL compilation error: error line 1 at position 35\n"
            + "Data type of virtual column does not match the data type of its expression for column 'B'. "
            + "Expected data type 'VARCHAR(16777216)', found 'NUMBER(38,0)'",
            refusal("CREATE OR REPLACE TABLE w2 (a INT, b VARCHAR AS (SUM(a)))"));
        assertEquals("1482|42601|SQL compilation error: error line 1 at position 35\n"
            + "Data type of virtual column does not match the data type of its expression for column 'B'. "
            + "Expected data type 'NUMBER(38,0)', found 'TIMESTAMP_LTZ(9)'",
            refusal("CREATE OR REPLACE TABLE w3 (a INT, b NUMBER AS (CURRENT_TIMESTAMP()))"));
    }

    @Test
    public void addColumnJudgesTheCallFirst() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE w4 (a INT)");
        assertEquals("11201|42611|SQL compilation error: error line 1 at position 40\n"
            + " Invalid usage of SUM aggregate function in B virtual column definition.",
            refusal("ALTER TABLE w4 ADD COLUMN b VARCHAR AS (SUM(a))"));
    }
}
