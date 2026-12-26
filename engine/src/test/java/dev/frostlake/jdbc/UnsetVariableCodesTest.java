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
 * A session variable that was never set is refused with the code and state 2211 / 02000, read as a value or named by
 * IDENTIFIER, and a stage handed to a function in a SQL function's body with 937 / 22023.
 */
public class UnsetVariableCodesTest extends BaseJdbcTest {

    /** The code, the state and the sentence a statement is refused with, on one line. */
    private String refusal(final String sql) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                statement.execute(sql);
            }
        });
        return refused.getErrorCode() + "|" + refused.getSQLState() + "|" + refused.getMessage().replace("\n", " | ");
    }

    @Test
    public void aVariableNeverSet() {
        assertEquals("2211|02000|SQL compilation error: error line 1 at position 7 | "
            + "Session variable '$NEVER_SET' does not exist", refusal("SELECT $never_set"));
        assertEquals("2211|02000|SQL compilation error: error line 1 at position 25 | "
            + "Session variable '$NEVER_SET' does not exist", refusal("SELECT * FROM IDENTIFIER($never_set)"));
    }

    @Test
    public void aSetThatWasRefusedLeavesTheVariableUnset() {
        refusal("SET kept_out = TO_VARIANT(1::FLOAT)");
        assertEquals("2211|02000|SQL compilation error: error line 1 at position 7 | "
            + "Session variable '$KEPT_OUT' does not exist", refusal("SELECT $kept_out"));
    }

    @Test
    public void aStageHandedToAFunctionInAFunctionsBody() {
        assertEquals("937|22023|SQL compilation error: error line 1 at position 7 | "
            + "invalid argument for function [UPPER] unexpected argument [@st] at position 0,",
            refusal("CREATE FUNCTION uses_stage() RETURNS VARCHAR AS $$SELECT UPPER(@st)$$"));
    }
}
