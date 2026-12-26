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

package dev.frostlake.functions;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public class Div0Test extends BaseDatabaseTest {

    private Object q(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        return rs.getRows().get(0).getValue(0);
    }

    @Test
    public void testNormalDivision() {
        assertEquals(5, ((Number) q("SELECT DIV0(10, 2)")).intValue());
    }

    @Test
    public void testDivideByZeroReturnsZero() {
        assertEquals(0, ((Number) q("SELECT DIV0(10, 0)")).intValue());
    }

    @Test
    public void testNullDivisorFollowsStandardDivision() {
        // DIV0 only special-cases a zero divisor; a NULL divisor divides to NULL.
        assertNull(q("SELECT DIV0(10, NULL)"));
    }

    @Test
    public void testNullDividendReturnsNull() {
        assertNull(q("SELECT DIV0(NULL, 5)"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and an argument of the wrong type is named by its type. */
    @Test
    public void argumentsAreCountedAndTyped() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [DIV0(1)], expected 2, got 1",
            StatementAnswers.refusalOf(engine, "SELECT DIV0(1)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [DIV0(1, 2, 3)] expected 2, got 3",
            StatementAnswers.refusalOf(engine, "SELECT DIV0(1, 2, 3)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "Invalid argument types for function 'DIV0': (BOOLEAN, NUMBER(1,0))",
            StatementAnswers.refusalOf(engine, "SELECT DIV0(TRUE, 1)"));
        assertEquals(
            "Numeric value 'a' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT DIV0('a', 1)"));
    }
}
