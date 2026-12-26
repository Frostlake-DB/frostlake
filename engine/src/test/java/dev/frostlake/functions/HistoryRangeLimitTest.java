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

/** How far back the history functions take the start of a range: seven days, and TASK_HISTORY three hours more. */
public class HistoryRangeLimitTest extends MeasuredCellsTestSupport {

    private static final String TOO_OLD =
        "REFUSED SQL compilation error: | Cannot retrieve data from more than 7 days ago";

    private void assertFrom(final String expected, final String call, final int hoursAgo) {
        assertAnswer(expected, "SELECT COUNT(*) >= 0 FROM TABLE(INFORMATION_SCHEMA." + call + " => DATEADD('hour', -"
            + hoursAgo + ", CURRENT_TIMESTAMP())))");
    }

    @Test
    public void aRangeStartsInTheLastSevenDays() {
        for (final String call : new String[] {"QUERY_HISTORY(END_TIME_RANGE_START",
            "QUERY_HISTORY_BY_SESSION(END_TIME_RANGE_START", "ALERT_HISTORY(SCHEDULED_TIME_RANGE_START",
            "DYNAMIC_TABLE_REFRESH_HISTORY(DATA_TIMESTAMP_START"}) {
            assertFrom("true", call, 167);
            assertFrom(TOO_OLD, call, 169);
        }
    }

    @Test
    public void taskHistoryTakesThreeHoursMore() {
        assertFrom("true", "TASK_HISTORY(SCHEDULED_TIME_RANGE_START", 170);
        assertFrom(TOO_OLD, "TASK_HISTORY(SCHEDULED_TIME_RANGE_START", 172);
    }

    @Test
    public void anEndMayBeOlder() {
        assertFrom("true", "QUERY_HISTORY(END_TIME_RANGE_END", 192);
        assertFrom("true", "TASK_HISTORY(SCHEDULED_TIME_RANGE_END", 192);
    }
}
