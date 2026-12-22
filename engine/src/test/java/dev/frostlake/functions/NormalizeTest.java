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

/**
 * NORMALIZE(value, lower, upper): where the value lies between the bounds, {@code (value - lower) / (upper - lower)}
 * as a FLOAT, not held to the range. A NULL in any place answers NULL, a lower bound that is not below the upper is
 * refused, and the function takes its three arguments.
 */
public class NormalizeTest extends BaseDatabaseTest {
    private double normalized(final String call) {
        return ((Number) engine.executeQuery("SELECT " + call).getRows().get(0).getValue(0)).doubleValue();
    }

    @Test
    public void theValueIsPlacedBetweenTheBounds() {
        assertEquals(0.0, normalized("NORMALIZE(0, 0, 10)"), 1e-12);
        assertEquals(0.5, normalized("NORMALIZE(5, 0, 10)"), 1e-12);
        assertEquals(1.0, normalized("NORMALIZE(10, 0, 10)"), 1e-12);
        assertEquals(-0.5, normalized("NORMALIZE(-5, 0, 10)"), 1e-12);
        assertEquals(1.5, normalized("NORMALIZE(15, 0, 10)"), 1e-12);
        assertEquals(0.25, normalized("NORMALIZE(2.5, 0, 10)"), 1e-12);
        assertEquals(0.5, normalized("NORMALIZE('2024-01-16'::DATE, '2024-01-01'::DATE, '2024-01-31'::DATE)"), 1e-12);
        assertEquals("[FLOAT[DOUBLE]]",
            StatementAnswers.firstRowOf(engine, "SELECT SYSTEM$TYPEOF(NORMALIZE(5, 0, 10))").toString());
    }

    @Test
    public void aNullInAnyPlaceAnswersNull() {
        assertEquals("[null, null, null]", StatementAnswers.firstRowOf(engine,
            "SELECT NORMALIZE(NULL, 0, 10), NORMALIZE(5, NULL, 10), NORMALIZE(5, 0, NULL)").toString());
        engine.execute("CREATE TABLE nz (id INT, v INT)");
        engine.execute("INSERT INTO nz VALUES (1, 5), (2, NULL)");
        assertEquals("[null]", StatementAnswers.firstRowOf(engine, "SELECT NORMALIZE(v, 0, 10) FROM nz WHERE id = 2").toString());
    }

    @Test
    public void aLowerBoundNotBelowTheUpperIsRefused() {
        assertEquals("Invalid range for normalization function: lower bound 10, upper bound 0",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(5, 10, 0)"));
        assertEquals("Invalid range for normalization function: lower bound 5, upper bound 5",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(5, 5, 5)"));
    }

    @Test
    public void argumentsAreCountedAndTyped() {
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "not enough arguments for function [NORMALIZE(1, 2)], expected 3, got 2",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(1, 2)"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "too many arguments for function [NORMALIZE(1, 2, 3, 4)] expected 3, got 4",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(1, 2, 3, 4)"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'NORMALIZE': (ARRAY, NUMBER(1,0), NUMBER(2,0))",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE([1], 0, 10)"));
    }

    /** A BOOLEAN is no value on a linear scale, as the value or as a bound, and a bound's text has to spell a number. */
    @Test
    public void aBooleanAndATextThatSpellsNoNumberAreRefused() {
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'NORMALIZE': (BOOLEAN, NUMBER(1,0), NUMBER(2,0))",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(TRUE, 0, 10)"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'NORMALIZE': (NUMBER(1,0), BOOLEAN, NUMBER(2,0))",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(1, TRUE, 10)"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'NORMALIZE': (NUMBER(1,0), NUMBER(1,0), BOOLEAN)",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(1, 0, FALSE)"));
        assertEquals("Numeric value 'a' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(1, 'a', 10)"));
        assertEquals("Numeric value 'b' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT NORMALIZE(1, 0, 'b')"));
        assertEquals("[0.5]", StatementAnswers.firstRowOf(engine, "SELECT NORMALIZE(5, '0', '10')").toString(),
            "a bound's text that spells a number is read as it");
    }
}
