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
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** GETBIT(integer, position) — the 0/1 bit at the 0-based position counting from the LSB. */
public class GetbitTest extends BaseDatabaseTest {

    private long num(final String sql) {
        return ((Number) engine.executeQuery(sql).getRows().get(0).getValue(0)).longValue();
    }

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void bitZeroOfEleven() {
        // 11 = binary 1011, LSB is 1.
        assertEquals(1L, num("SELECT GETBIT(11, 0)"));
    }

    @Test
    public void bitTwoOfEleven() {
        // 11 = binary 1011, bit 2 is 0.
        assertEquals(0L, num("SELECT GETBIT(11, 2)"));
    }

    @Test
    public void positionBeyondSetBitsIsZero() {
        assertEquals(0L, num("SELECT GETBIT(11, 100)"));
    }

    @Test
    public void nullArgumentYieldsNull() {
        assertNull(scalar("SELECT GETBIT(NULL, 0)"));
        assertNull(scalar("SELECT GETBIT(11, NULL)"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and an argument of the wrong type is named by its type. */
    @Test
    public void argumentsAreCountedAndTyped() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [GETBIT(1)], expected 2, got 1",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT(1)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [GETBIT(1, 2, 3)] expected 2, got 3",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT(1, 2, 3)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "Invalid argument types for function 'GETBIT': (BOOLEAN, NUMBER(1,0))",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT(TRUE, 1)"));
        assertEquals(
            "Numeric value 'a' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT('a', 1)"));
    }

    /** A place before the first is out of range as one past the last is, named as it is read. */
    @Test
    public void aPlaceBelowZeroIsOutOfRange() {
        assertEquals("Bit index -1 out of range; Should be between 0 and 127",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT(1, -1)"));
        assertEquals("Bit index -3 out of range; Should be between 0 and 127",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT(1, -2.5)"));
        assertEquals("Bit index 128 out of range; Should be between 0 and 127",
            StatementAnswers.refusalOf(engine, "SELECT GETBIT(1, 128)"));
        assertEquals(0L, num("SELECT GETBIT(1, 127)"));
    }
}
