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
 * Two texts at the edge of what a date or a time reads: {@code 24:00} is no TIME, as {@code 24:00:00} and
 * {@code 25:00} are none, and an ISO timestamp whose point has no digits after it reads as a DATE as it does as a
 * TIMESTAMP_NTZ.
 */
public class TemporalTextEdgesTest extends MeasuredCellsTestSupport {

    @Test
    public void theEndOfTheDayIsNoTime() {
        assertAnswer("REFUSED Time '24:00' is not recognized", "SELECT '24:00'::TIME");
        for (final String text : new String[] {"24:00", "24:00:00", "25:00"}) {
            final String refused = "REFUSED Time '" + text + "' is not recognized";
            assertEngineAnswer(refused, "SELECT '" + text + "'::TIME");
            assertEngineAnswer(refused, "SELECT TO_TIME('" + text + "')");
            assertEngineAnswer("null|null", "SELECT TRY_TO_TIME('" + text + "'), TRY_CAST('" + text + "' AS TIME)");
        }
        assertEngineAnswer("00:00|23:59", "SELECT '00:00'::TIME, '23:59'::TIME");
    }

    @Test
    public void aPointWithNoDigitsAfterItEndsATimestampReadAsADate() {
        assertAnswer("2026-01-01", "SELECT '2026-01-01T12:34:56.'::DATE");
        assertEngineAnswer("2026-01-01|2026-01-01",
            "SELECT TO_DATE('2026-01-01T12:34:56.'), TRY_TO_DATE('2026-01-01T12:34:56.')");
        assertEngineAnswer("REFUSED Date '2026-01-01T12:34:5.' is not recognized",
            "SELECT '2026-01-01T12:34:5.'::DATE");
    }
}
