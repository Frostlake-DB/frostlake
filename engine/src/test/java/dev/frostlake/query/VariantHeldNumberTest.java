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
 * A VARIANT holding a date, a time, a timestamp or a binary value is no number: where arithmetic, a numeric
 * function, SUM or AVG reads one, the account refuses the cast it fails - to REAL, or to FIXED where the function
 * takes whole numbers - spelling the member as the VARIANT prints it (live-verified). MAX, MIN and COUNT, which
 * read no number, answer; a VARIANT holding a number is computed with as before.
 */
public class VariantHeldNumberTest extends MeasuredCellsTestSupport {

    @Test
    public void aTemporalOrBinaryMemberIsRefusedWhereANumberIsRead() {
        engine.execute("ALTER SESSION SET TIMEZONE = 'UTC'");
        assertCells(new String[][] {
            {"SELECT ABS(TO_VARIANT('2020-01-01'::DATE))",
                "REFUSED Failed to cast variant value \"2020-01-01\" to REAL"},
            {"SELECT ROUND(TO_VARIANT('10:11:12'::TIME))",
                "REFUSED Failed to cast variant value \"10:11:12\" to REAL"},
            {"SELECT ABS(TO_VARIANT('2020-01-01 10:11:12'::TIMESTAMP_TZ))",
                "REFUSED Failed to cast variant value \"2020-01-01 10:11:12.000 Z\" to REAL"},
            {"SELECT SQRT(TO_VARIANT('2020-01-01 10:11:12'::TIMESTAMP_NTZ))",
                "REFUSED Failed to cast variant value \"2020-01-01 10:11:12.000\" to REAL"},
            {"SELECT LN(TO_VARIANT('10:11:12'::TIME)), 1",
                "REFUSED Failed to cast variant value \"10:11:12\" to REAL"},
            {"SELECT ABS(TO_VARIANT(X'FF'))", "REFUSED Failed to cast variant value \"FF\" to REAL"},
            {"SELECT BITAND(TO_VARIANT('2020-01-01'::DATE), 1)",
                "REFUSED Failed to cast variant value \"2020-01-01\" to FIXED"},
            {"SELECT TO_VARIANT('2020-01-01'::DATE) + 1",
                "REFUSED Failed to cast variant value \"2020-01-01\" to REAL"},
            {"SELECT 2 * TO_VARIANT('10:11:12'::TIME)",
                "REFUSED Failed to cast variant value \"10:11:12\" to REAL"},
            {"SELECT TO_VARIANT(X'FF') - 1", "REFUSED Failed to cast variant value \"FF\" to REAL"},
            {"SELECT TO_VARIANT('2020-01-01'::DATE) / 2",
                "REFUSED Failed to cast variant value \"2020-01-01\" to REAL"},
            {"SELECT -TO_VARIANT('2020-01-01'::DATE)",
                "REFUSED Failed to cast variant value \"2020-01-01\" to REAL"},
            {"SELECT SUM(TO_VARIANT('2020-01-01'::DATE))",
                "REFUSED Failed to cast variant value \"2020-01-01\" to REAL"},
            {"SELECT AVG(TO_VARIANT(X'FF'))", "REFUSED Failed to cast variant value \"FF\" to REAL"},
            {"SELECT SUM(V) FROM (SELECT TO_VARIANT('2020-01-01'::DATE) V UNION ALL SELECT TO_VARIANT(1))",
                "REFUSED Failed to cast variant value \"2020-01-01\" to REAL"},
        });
    }

    @Test
    public void whatReadsNoNumberAndAVariantsNumberAnswer() {
        assertCells(new String[][] {
            {"SELECT MAX(TO_VARIANT('2020-01-01'::DATE))::VARCHAR, MIN(TO_VARIANT(X'FF'))::VARCHAR,"
                + " COUNT(TO_VARIANT('10:11:12'::TIME))", "2020-01-01|FF|1"},
            {"SELECT '2020-01-01'::DATE + 1", "2020-01-02"},
            {"SELECT SUM(TO_VARIANT(5)) = 5, AVG(TO_VARIANT(4)) = 4, ABS(TO_VARIANT(-3)) = 3, TO_VARIANT(1) + 1 = 2,"
                + " SQRT(TO_VARIANT(16)) = 4", "true|true|true|true|true"},
        });
    }
}
