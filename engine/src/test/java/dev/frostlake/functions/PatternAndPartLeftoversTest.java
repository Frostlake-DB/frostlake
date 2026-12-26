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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * Edge cells of the text, date and counting functions: an ILIKE escape in upper case, the last part of a text split by
 * nothing, two spellings of a date part, and one instant written in two zones.
 */
public class PatternAndPartLeftoversTest extends MeasuredCellsTestSupport {

    @Test
    public void ilikeFoldsItsEscape() {
        assertCells(new String[][] {
            {"SELECT 'a%' ILIKE 'aX%' ESCAPE 'X', 'a%' ILIKE ANY ('aX%') ESCAPE 'X', 'a%' LIKE 'aX%' "
                + "ESCAPE 'X'",
                "true|true|true"},
            {"SELECT 'ab' ILIKE 'aX%' ESCAPE 'X'", "false", ENGINE_ONLY},
        });
    }

    @Test
    public void anEmptyDelimiterLeavesOnePart() {
        assertCells(new String[][] {
            {"SELECT SPLIT_PART('abc', '', -1), SPLIT_PART('abc', '', 1), SPLIT_PART('abc', '', 2)", "abc|abc|"},
            {"SELECT SPLIT_PART('abc', '', -2)", "", ENGINE_ONLY},
        });
    }

    @Test
    public void datePartSpellings() {
        assertCells(new String[][] {
            {"SELECT DATEADD(yyy, 1, '2024-01-01'::DATE)::VARCHAR", "2025-01-01"},
            {"SELECT TO_CHAR(DATEADD(nsecond, 1, '2024-01-01'::TIMESTAMP_NTZ), 'YYYY-MM-DD "
                + "HH24:MI:SS.FF9')",
                "2024-01-01 00:00:00.000000001"},
        });
    }

    @Test
    public void aMonthOfOneDigitBeforeAYear() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('1 2020', 'MOYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('01 2020', 'MOYYYY')::VARCHAR",
                "REFUSED Can't parse '01 2020' as date with format 'MOYYYY'"},
        });
    }

    @Test
    public void oneInstantIsCountedOnce() {
        assertCells(new String[][] {
            {"SELECT APPROX_COUNT_DISTINCT(x), COUNT(DISTINCT x) FROM (SELECT '2024-01-04 10:00 "
                + "+01:00'::TIMESTAMP_TZ AS x UNION ALL SELECT '2024-01-04 09:00 +00:00'::TIMESTAMP_TZ)",
                "1|1"},
        });
    }
}
