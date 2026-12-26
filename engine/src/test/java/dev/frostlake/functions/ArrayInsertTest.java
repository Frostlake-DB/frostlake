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

/** ARRAY_INSERT(array, pos, element) — 0-based insert, shifting later elements right. */
public class ArrayInsertTest extends BaseDatabaseTest {

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void insertsAtIndex() {
        assertEquals("[0,1,9,2,3]", scalar("SELECT ARRAY_INSERT(ARRAY_CONSTRUCT(0, 1, 2, 3), 2, 9)").toString());
    }

    @Test
    public void appendsWhenPosEqualsSize() {
        assertEquals("[1,2,3,9]", scalar("SELECT ARRAY_INSERT(ARRAY_CONSTRUCT(1, 2, 3), 3, 9)").toString());
    }

    @Test
    public void negativePosCountsFromEnd() {
        // -1 inserts before the last element.
        assertEquals("[0,1,2,9,3]", scalar("SELECT ARRAY_INSERT(ARRAY_CONSTRUCT(0, 1, 2, 3), -1, 9)").toString());
    }

    @Test
    public void nullArrayIsNull() {
        assertNull(scalar("SELECT ARRAY_INSERT(NULL, 0, 9)"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and an argument of the wrong type is named by its type. */
    @Test
    public void argumentsAreCountedAndTyped() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [ARRAY_INSERT(ARRAY_CONSTRUCT(1), 0)], expected 3, got 2",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_INSERT([1], 0)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [ARRAY_INSERT(ARRAY_CONSTRUCT(1), 0, 2, 3)] expected 3, got 4",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_INSERT([1], 0, 2, 3)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "Invalid argument types for function 'ARRAY_INSERT': (NUMBER(1,0), NUMBER(1,0), NUMBER(1,0))",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_INSERT(1, 0, 2)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "Invalid argument types for function 'ARRAY_INSERT': (ARRAY, BOOLEAN, NUMBER(1,0))",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_INSERT([1], TRUE, 2)"));
    }
}
