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

package dev.frostlake.scripting;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * What a VARCHAR variable holds of a value that is no text: the text the cast to VARCHAR gives it, as a RETURN
 * under a text type does. A timestamp is spelled in the session's output format and never in java.time's, a
 * small decimal keeps its digits in place and never takes an exponent, and the declared width is checked against
 * that text. A value fetched from a cursor, selected INTO the variable, assigned to it and given as its DEFAULT
 * all read the same.
 */
public class TextVariableOfTimeAndDecimalTest extends MeasuredCellsTestSupport {

    private static String block(final String declarations, final String body) {
        return "DECLARE " + declarations + " BEGIN " + body + " RETURN r; END;";
    }

    @Test
    public void aTimestampIsSpelledInTheSessionsOutputFormat() {
        assertEngineAnswer("2024-01-15 10:20:30.000",
            block("r VARCHAR;", "r := '2024-01-15 10:20:30'::TIMESTAMP_NTZ;"));
        assertEngineAnswer("2024-01-15 10:20:30.000",
            block("r VARCHAR DEFAULT '2024-01-15 10:20:30'::TIMESTAMP_NTZ;", ""));
        assertEngineAnswer("2024-01-15 10:20:30.000",
            block("t TIMESTAMP_NTZ DEFAULT '2024-01-15 10:20:30'; r VARCHAR;", "r := t;"));
        assertEngineAnswer("2024-01-15 10:20:30.000",
            block("r VARCHAR;", "SELECT '2024-01-15 10:20:30'::TIMESTAMP_NTZ INTO r;"));
        assertEngineAnswer("2024-01-15 10:20:30.000",
            block("c CURSOR FOR SELECT '2024-01-15 10:20:30'::TIMESTAMP_NTZ AS v; r VARCHAR;",
                "OPEN c; FETCH c INTO r;"));
        assertEngineAnswer("2024-01-15 10:20:30.000 +0200",
            block("r VARCHAR;", "r := '2024-01-15 10:20:30 +02:00'::TIMESTAMP_TZ;"));
        assertEngineAnswer("2024-01-15", block("r VARCHAR;", "r := '2024-01-15'::DATE;"));
        assertEngineAnswer("10:20:30", block("r VARCHAR;", "r := '10:20:30'::TIME;"));
    }

    /** DATEADD over a text is a TIMESTAMP_NTZ, and a USING list hands a DATE over as its text. */
    @Test
    public void aDateShiftedThroughABindReadsAsATimestampsText() {
        assertEngineAnswer("2024-01-16 00:00:00.000",
            block("x DATE DEFAULT '2024-01-15'; c CURSOR FOR SELECT DATEADD(day, 1, ?) AS v; r VARCHAR;",
                "OPEN c USING (x); FETCH c INTO r;"));
        assertEngineAnswer("2024-01-16 00:00:00.000",
            block("r VARCHAR;", "SELECT DATEADD(day, 1, '2024-01-15') INTO r;"));
        assertEngineAnswer("2024-01-16",
            block("r VARCHAR;", "SELECT DATEADD(day, 1, '2024-01-15'::DATE) INTO r;"));
        assertEngineAnswer("2024-01-15 11:20:30.000",
            block("r VARCHAR;", "r := DATEADD(hour, 1, '2024-01-15 10:20:30');"));
    }

    @Test
    public void theSessionsFormatIsFollowed() {
        engine.execute("ALTER SESSION SET TIMESTAMP_NTZ_OUTPUT_FORMAT = 'YYYY/MM/DD HH24:MI'");
        try {
            assertEngineAnswer("2024/01/15 10:20",
                block("r VARCHAR;", "r := '2024-01-15 10:20:30'::TIMESTAMP_NTZ;"));
        } finally {
            engine.execute("ALTER SESSION UNSET TIMESTAMP_NTZ_OUTPUT_FORMAT");
        }
    }

    @Test
    public void theDeclaredWidthIsCheckedAgainstThatText() {
        assertEngineAnswer("REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 33 : String "
                + "'2024-01-15' is too long and would be truncated",
            block("r VARCHAR(5);", "r := '2024-01-15'::DATE;"));
        assertEngineAnswer("2024-01-15 10:20:30.000",
            block("r VARCHAR(23);", "r := '2024-01-15 10:20:30'::TIMESTAMP_NTZ;"));
    }

    /** A number's text follows its type's scale: the literal 1.50 is a NUMBER(2,1), so its last zero is not kept. */
    @Test
    public void aNumbersTextFollowsItsScale() {
        assertEngineAnswer("1.5", block("r VARCHAR;", "r := 1.50;"));
        assertEngineAnswer("1.50", block("r VARCHAR;", "r := 1.50::NUMBER(3,2);"));
        assertEngineAnswer("1.50", block("n NUMBER(3,2) DEFAULT 1.5; r VARCHAR;", "r := n;"));
        assertEngineAnswer("1.5|1.50", "SELECT 1.50::VARCHAR, 1.50::NUMBER(3,2)::VARCHAR");
    }

    /** A decimal below a millionth keeps its digits, a bare one and one a VARIANT holds alike. */
    @Test
    public void aSmallDecimalKeepsItsDigitsInPlace() {
        assertEngineAnswer("0.0000001", block("r VARCHAR;", "r := 0.0000001;"));
        assertEngineAnswer("0.0000001", block("r VARCHAR;", "r := 0.0000001::VARIANT;"));
        assertEngineAnswer("0.0000001", block("r VARCHAR;", "r := TO_VARIANT(0.0000001);"));
        assertEngineAnswer("0.0000001", block("r VARCHAR;", "SELECT 0.0000001::VARIANT INTO r;"));
        assertEngineAnswer("0.0000001", block("r VARCHAR;", "SELECT 0.0000001 INTO r;"));
        assertEngineAnswer("-0.00000012", block("r VARCHAR;", "r := -0.00000012;"));
        assertEngineAnswer("0.0000001|0.0000001",
            "SELECT (0.0000001::VARIANT)::VARCHAR, TO_VARIANT(0.0000001)::VARCHAR");
        assertAnswer("0.0000001|0.0000001",
            "SELECT TO_VARIANT(0.0000001)::VARCHAR, TO_JSON(TO_VARIANT(0.0000001))");
    }
}
