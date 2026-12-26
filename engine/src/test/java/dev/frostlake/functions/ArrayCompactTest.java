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

/** ARRAY_COMPACT(array) — removes null elements. */
public class ArrayCompactTest extends BaseDatabaseTest {

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void removesNullElements() {
        assertEquals("[1,2,3]", scalar("SELECT ARRAY_COMPACT(ARRAY_CONSTRUCT(1, NULL, 2, NULL, 3))").toString());
    }

    @Test
    public void allNullBecomesEmpty() {
        assertEquals("[]", scalar("SELECT ARRAY_COMPACT(ARRAY_CONSTRUCT(NULL, NULL))").toString());
    }

    @Test
    public void nullInputIsNull() {
        assertNull(scalar("SELECT ARRAY_COMPACT(NULL)"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and an argument of the wrong type is named by its type. */
    @Test
    public void argumentsAreCountedAndTyped() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [ARRAY_COMPACT()], expected 1, got 0",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_COMPACT()"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [ARRAY_COMPACT(ARRAY_CONSTRUCT(1), ARRAY_CONSTRUCT(2))] expected 1, got 2",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_COMPACT([1], [2])"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "Invalid argument types for function 'ARRAY_COMPACT': (VARCHAR(1))",
            StatementAnswers.refusalOf(engine, "SELECT ARRAY_COMPACT('a')"));
    }
}
