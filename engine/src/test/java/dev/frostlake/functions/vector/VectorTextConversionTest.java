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
package dev.frostlake.functions.vector;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A VECTOR converts to text by a CAST or by the conversion function called with it alone, and by nothing else.
 *
 * <p>★ THE FACTS ARE NOT IN TENSION, and telling them apart is the whole task: selecting a vector
 * prints its elements on both engines, and a cast to a string type or TO_VARCHAR of the vector gives its text —
 * a FLOAT vector's elements in scientific notation at fifteen decimal places, not the six a selected vector
 * shows — but the conversion beside a format and both spellings of concatenation are refused.
 *
 * <p>★ TWO SENTENCE FAMILIES, chosen by WHICH construct asked:
 * <ul>
 *   <li>the CONVERSION CALL with a format counts its arguments and quotes the whole call back —
 *       {@code too many arguments for function [TO_VARCHAR(VT.V, 'x')] expected 1, got 2} — at the call;</li>
 *   <li>the CONCATENATIONS list argument types and DO carry a position — anchored on the operator's
 *       own offset — and spell the vector's full declared type, element type and dimension included.</li>
 * </ul>
 *
 * <p>★ THE CALL IS ECHOED FROM THE RESOLVED PLAN, not the source text: a column comes back qualified
 * and upper-cased. Sibling of the rule the structured types already follow.
 */
public class VectorTextConversionTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE vt (v VECTOR(FLOAT, 3), i VECTOR(INT, 2), s VARCHAR)");
        engine.execute("INSERT INTO vt SELECT [1.0, 0.1234567, 3.5]::VECTOR(FLOAT, 3),"
            + " [7, 8]::VECTOR(INT, 2), 'x'");
    }

    /** One scalar, as text, or the refusal. */
    private String answer(final String sql) {
        try {
            final ResultSet rs = engine.executeQuery(sql);
            rs.next();
            return String.valueOf(rs.getValue(0));
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage()).replace('\n', '|');
        }
    }

    /** ★ The display path is untouched — the cell that keeps the refusals from being a blanket ban. */
    @Test
    public void avectorStillRenders() {
        assertEquals("[1.000000,0.123457,3.500000]", answer("SELECT v FROM vt"),
            "selecting a vector prints its elements; only asking for that text as a STRING refuses");
        assertEquals("VECTOR(FLOAT, 3)[LOB]", answer("SELECT SYSTEM$TYPEOF(v) FROM vt"));
    }

    /** The conversion function called with the vector alone answers the text its cast gives. */
    @Test
    public void theConversionOfTheVectorAloneGivesItsText() {
        assertEquals("[1,2,3]", answer("SELECT TO_VARCHAR([1,2,3]::VECTOR(INT,3))"));
        assertEquals("[7,8]", answer("SELECT TO_VARCHAR(i) FROM vt"));
        assertEquals("null", answer("SELECT TO_VARCHAR(NULL::VECTOR(INT, 2))"));
    }

    /** A FLOAT vector's text, and the function's other spelling. */
    @Test
    public void theConversionSpellsAFloatVectorAsItsCastDoes() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the FLOAT vector and the TO_CHAR spelling are the engine's");
        assertEquals("[1.000000000000000e+00,1.234567016363144e-01,3.500000000000000e+00]",
            answer("SELECT TO_VARCHAR(v) FROM vt"));
        assertEquals("[7,8]", answer("SELECT TO_CHAR(i) FROM vt"));
    }

    /** ★ Beside a format: one argument too many, the whole call quoted, the conversion named as written. */
    @Test
    public void theConversionWithAFormatQuotesTheWholeCall() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the conversion beside a format is the engine's");
        assertEquals("SQL compilation error: error line 1 at position 7|too many arguments for function"
            + " [TO_VARCHAR(VT.V, 'x')] expected 1, got 2",
            answer("SELECT TO_VARCHAR(v, 'x') FROM vt"),
            "the format is echoed rather than complained about");
        assertEquals("SQL compilation error: error line 1 at position 7|too many arguments for function"
            + " [TO_CHAR(VT.I, 'x')] expected 1, got 2",
            answer("SELECT TO_CHAR(i, 'x') FROM vt"));
    }

    /** ★ A CAST to a string type gives the vector's text, whose FLOAT elements read in scientific notation. */
    @Test
    public void theCastsGiveTheVectorsText() {
        assertEquals("[1.000000000000000e+00,1.234567016363144e-01,3.500000000000000e+00]",
            answer("SELECT v::VARCHAR FROM vt"),
            "each element is its exact binary value at fifteen decimal places");
        assertEquals("[1.000000000000000e+00,1.234567016363144e-01,3.500000000000000e+00]",
            answer("SELECT CAST(v AS VARCHAR(100)) FROM vt"));
        assertEquals("[7,8]", answer("SELECT i::VARCHAR FROM vt"), "an INT vector reads as its numbers");
        assertEquals("[7,8]x", answer("SELECT i::VARCHAR || 'x' FROM vt"), "and the text joins as any text does");
        assertEquals("SQL compilation error:|Function TRY_CAST cannot be used with arguments of types"
            + " VECTOR(INT, 2) and VARCHAR(134217728)",
            answer("SELECT TRY_CAST(i AS VARCHAR) FROM vt"), "TRY_CAST takes no vector to convert");
    }

    /** A string type too narrow for the vector's text refuses it. */
    @Test
    public void aCastToATextTooNarrowIsRefused() {
        assertEquals("String '[1,2,3]' is too long and would be truncated",
            answer("SELECT [1,2,3]::VECTOR(INT,3)::VARCHAR(3)"));
        assertEquals("[1,2,3]", answer("SELECT [1,2,3]::VECTOR(INT,3)::VARCHAR(7)"));
    }

    /** ★ The CONCATENATION family: argument types listed, positioned on the operator itself. */
    @Test
    public void theconcatenationsListTypesAndCarryAPosition() {
        assertEquals("SQL compilation error: error line 1 at position 11|Invalid argument types for"
            + " function '||': (VARCHAR(1), VECTOR(FLOAT, 3))",
            answer("SELECT 'x' || v FROM vt"),
            "the full declared type is spelled out, dimension included");
        assertEquals("SQL compilation error: error line 1 at position 9|Invalid argument types for"
            + " function '||': (VECTOR(FLOAT, 3), VARCHAR(1))",
            answer("SELECT v || 'x' FROM vt"),
            "★ the position follows the OPERATOR, so the other order moves it");
        assertEquals("SQL compilation error: error line 1 at position 9|Invalid argument types for"
            + " function '||': (VECTOR(FLOAT, 3), VECTOR(FLOAT, 3))",
            answer("SELECT v || v FROM vt"),
            "two vectors do not join each other either");
        assertEquals("SQL compilation error: error line 1 at position 20|Invalid argument types for"
            + " function '||': (VARCHAR(1), VECTOR(FLOAT, 3))",
            answer("SELECT s, s, s, 'x' || v FROM vt"),
            "★ and moving the operator along the line moves the position with it");
        assertEquals("SQL compilation error: error line 1 at position 11|Invalid argument types for"
            + " function '||': (VARCHAR(1), VECTOR(INT, 2))",
            answer("SELECT 'x' || i FROM vt"),
            "an INT vector spells its own element type and dimension");
        assertEquals("SQL compilation error: error line 1 at position 11|Invalid argument types for"
            + " function '||': (VARCHAR(1), VECTOR(INT, 3))",
            answer("SELECT 'x' || [1,2,3]::VECTOR(INT,3)"), "a vector written in place is refused alike");
    }

    /** ★ CONCAT is the same refusal under its own name, anchored on the function instead. */
    @Test
    public void thefunctionSpellingNamesItself() {
        assertEquals("SQL compilation error: error line 1 at position 7|Invalid argument types for"
            + " function 'CONCAT': (VECTOR(FLOAT, 3), VARCHAR(1))",
            answer("SELECT CONCAT(v, 'x') FROM vt"),
            "the operator and the function are one operation reported under two names");
    }
}
