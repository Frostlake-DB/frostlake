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

package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * LIKE_ALL, LIKE_ANY and ILIKE_ANY, the names of the multi-pattern LIKE operators, called as functions: the subject,
 * the escape, then the patterns. Fewer than three arguments are refused by the count with the call echoed as the
 * operator over its operands; the escape is one character or NULL. COUNT_INTERNAL is refused by its count below two
 * arguments (live-verified).
 */
public class LikeQuantifiedFunctionFormTest extends MeasuredCellsTestSupport {

    @Test
    public void aCallOfThreeArgumentsOrMoreMatches() {
        assertCells(new String[][] {
            {"SELECT LIKE_ALL('abc', '!', 'a%')", "true"},
            {"SELECT LIKE_ALL('abc', 'a', 'b')", "false"},
            {"SELECT ILIKE_ANY('ABC', '\\\\', 'a%')", "true"},
            {"SELECT LIKE_ANY('abc', NULL, 'a%')", "true"},
            {"SELECT LIKE_ALL('a%c', '!', 'a!%c'), LIKE_ANY('abc', '!', NULL, NULL)", "true|null"},
            {"SELECT LIKE_ALL(v, '!', 'a%', '%c'), LIKE_ANY(v, '!', 'x%', NULL), ILIKE_ANY(v, NULL, 'A%') "
                + "FROM (SELECT 'abc' v UNION ALL SELECT NULL)", "true|false|true ;; null|null|null"},
        });
    }

    @Test
    public void tooFewArgumentsAreCountedWithAnOperatorEcho() {
        assertCells(new String[][] {
            {"SELECT LIKE_ALL('abc', 'a%')", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function ['abc' LIKE_ALL 'a%'], expected 3, got 2"},
            {"SELECT like_any('abc', 'a%')", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function ['abc' LIKE_ANY 'a%'], expected 3, got 2"},
            {"SELECT ILIKE_ANY('abc', 'a%')", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function ['abc' ILIKE_ANY 'a%'], expected 3, got 2"},
            {"SELECT LIKE_ALL('abc')", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function ['abc'], expected 3, got 1"},
            {"SELECT LIKE_ALL()", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function [], expected 3, got 0"},
            {"SELECT LIKE_ALL(NULL, 'a')", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function [null LIKE_ALL 'a'], expected 3, got 2"},
            {"SELECT LIKE_ALL(1 + 2, -3)", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function [(1 + 2) LIKE_ALL -3], expected 3, got 2"},
            {"SELECT LIKE_ALL('a' || 'b', UPPER('x'))", "REFUSED SQL compilation error: error line 1 at position 7 | "
                + "not enough arguments for function [('a' || 'b') LIKE_ALL (UPPER('x'))], expected 3, got 2"},
            {"SELECT 1 FROM (SELECT 1) WHERE LIKE_ANY('abc', 'a%')", "REFUSED SQL compilation error: error line 1 at "
                + "position 31 | not enough arguments for function ['abc' LIKE_ANY 'a%'], expected 3, got 2"},
            {"SELECT LIKE_ALL(DISTINCT 'abc', 'a%')",
                "REFUSED SQL compilation error: | invalid use of 'distinct' for function ''abc' LIKE_ALL 'a%''"},
            {"SELECT ILIKE_ALL('abc', 'a%')", "REFUSED SQL compilation error: | Unknown function ILIKE_ALL."},
        });
    }

    @Test
    public void theEscapeIsOneCharacter() {
        assertCells(new String[][] {
            {"SELECT LIKE_ALL('abc', 'a%', 'b%')",
                "REFUSED SQL compilation error: | invalid value ['a%'] for parameter 'escape'"},
            {"SELECT LIKE_ANY('abc', '', 'a%', 'x%')",
                "REFUSED SQL compilation error: | invalid value [''] for parameter 'escape'"},
            {"SELECT LIKE_ALL('abc', 1, 'b')",
                "REFUSED SQL compilation error: | invalid value [1] for parameter 'escape'"},
        });
    }

    @Test
    public void countInternalIsCounted() {
        assertCells(new String[][] {
            {"SELECT COUNT_INTERNAL(1)", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function [COUNT_INTERNAL(1)], expected 2, got 1"},
            {"SELECT COUNT_INTERNAL()", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function [COUNT_INTERNAL()], expected 2, got 0"},
            {"SELECT COUNT_INTERNAL('a' || 'b')", "REFUSED SQL compilation error: error line 1 at position 7 | not "
                + "enough arguments for function [COUNT_INTERNAL('a' || 'b')], expected 2, got 1"},
        });
    }

    @Test
    public void theCountIsRefusedWithItsCode() {
        assertCells(new String[][] {
            {"""
                BEGIN
                  EXECUTE IMMEDIATE 'SELECT LIKE_ALL(''abc'', ''a%'')';
                  RETURN 'ran';
                EXCEPTION
                  WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE;
                END""", "938 22023"},
            {"""
                BEGIN
                  EXECUTE IMMEDIATE 'SELECT LIKE_ALL(''abc'', ''ab'', ''a%'')';
                  RETURN 'ran';
                EXCEPTION
                  WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE;
                END""", "1008 22023"},
        });
    }

    @Test
    public void aNullSubjectAnswersNullAndANullPatternIsSkipped() {
        assertCells(new String[][] {
            {"SELECT LIKE_ALL(NULL, '!', 'a%'), ILIKE_ANY(NULL, '!', 'a%')", "null|null"},
            {"SELECT LIKE_ALL('abc', '!', 'a%', NULL), LIKE_ALL('abc', '!', 'x%', NULL), LIKE_ALL('abc', '!', NULL)",
                "true|false|null"},
            {"SELECT ILIKE_ANY('ABC', '!', 'a%', NULL), ILIKE_ANY('ABC', '!', 'x%', NULL), ILIKE_ANY('ABC', '!', NULL, NULL)",
                "true|false|null"},
            {"SELECT LIKE_ALL('abc', NULL, 'a%', '%c'), ILIKE_ANY('ABC', NULL, 'x', 'a%')", "true|true"},
        });
    }

    @Test
    public void everyPatternOrAnyPatternDecides() {
        assertCells(new String[][] {
            {"SELECT LIKE_ALL('abc', '!', 'a%', '%c'), LIKE_ALL('abc', '!', 'a%', '%d'), LIKE_ALL('ABC', '!', 'a%')",
                "true|false|false"},
            {"SELECT ILIKE_ANY('ABC', '!', 'x%', '%c'), ILIKE_ANY('ABC', '!', 'x%', '%d')", "true|false"},
            {"SELECT ILIKE_ANY()", "REFUSED SQL compilation error: error line 1 at position 7 | not enough "
                + "arguments for function [], expected 3, got 0"},
            {"SELECT ILIKE_ANY('abc', 'ab', 'a%')",
                "REFUSED SQL compilation error: | invalid value ['ab'] for parameter 'escape'"},
        });
    }

    /** A subject or a pattern the operator refuses by its type is refused in a call as well, at the call. */
    @Test
    public void aCallRefusesTheTypesItsOperatorRefuses() {
        assertCells(new String[][] {
            {"SELECT LIKE_ALL([1], '!', 'a')", "REFUSED SQL compilation error: error line 1 at position 7 | Invalid "
                + "argument types for function 'LIKE_ALL': (ARRAY, VARCHAR(1), VARCHAR(1))"},
            {"SELECT ILIKE_ANY('a', '!', [1])", "REFUSED SQL compilation error: error line 1 at position 7 | Invalid "
                + "argument types for function 'ILIKE_ANY': (VARCHAR(1), VARCHAR(1), ARRAY)"},
            {"SELECT LIKE_ANY('a', NULL, NULL, OBJECT_CONSTRUCT('a', 1))", "REFUSED SQL compilation error: error line "
                + "1 at position 7 | Invalid argument types for function 'LIKE_ANY': (VARCHAR(1), NULL, OBJECT)"},
            {"SELECT LIKE_ALL(X'61', '!', 'a')", "REFUSED SQL compilation error: error line 1 at position 7 | Invalid "
                + "argument types for function 'LIKE_ALL': (BINARY(1), VARCHAR(1), VARCHAR(1))"},
            {"SELECT [1] LIKE ALL ('a') ESCAPE '!'", "REFUSED SQL compilation error: error line 1 at position 11 | "
                + "Invalid argument types for function 'LIKE_ALL': (ARRAY, VARCHAR(1), VARCHAR(1))"},
            {"SELECT LIKE_ALL(1, '!', '1'), ILIKE_ANY(TRUE, '!', 'TRUE')", "true|true"},
        });
    }
}
