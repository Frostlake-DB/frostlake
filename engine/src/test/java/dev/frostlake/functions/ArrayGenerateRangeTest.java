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

/** ARRAY_GENERATE_RANGE(start, stop [, step]) — start inclusive to stop exclusive. */
public class ArrayGenerateRangeTest extends BaseDatabaseTest {

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void defaultStepStopExclusive() {
        assertEquals("[2,3,4]", scalar("SELECT ARRAY_GENERATE_RANGE(2, 5)").toString());
    }

    @Test
    public void positiveStep() {
        assertEquals("[5,15]", scalar("SELECT ARRAY_GENERATE_RANGE(5, 25, 10)").toString());
    }

    @Test
    public void negativeStep() {
        assertEquals("[-5,-15]", scalar("SELECT ARRAY_GENERATE_RANGE(-5, -25, -10)").toString());
    }

    @Test
    public void nullInputIsNull() {
        assertNull(scalar("SELECT ARRAY_GENERATE_RANGE(NULL, 5)"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and an argument of the wrong type is named by its type. */
    @Test
    public void argumentsAreCountedAndTyped() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [ARRAY_GENERATE_RANGE(1)], expected 2, got 1",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_GENERATE_RANGE(1)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [ARRAY_GENERATE_RANGE(1, 2, 3, 4)] expected 3, got 4",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_GENERATE_RANGE(1, 2, 3, 4)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "Invalid argument types for function 'ARRAY_GENERATE_RANGE': (BOOLEAN, NUMBER(1,0))",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_GENERATE_RANGE(TRUE, 2)"));
        assertEquals(
            "Numeric value 'a' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_GENERATE_RANGE('a', 2)"));
    }
}
