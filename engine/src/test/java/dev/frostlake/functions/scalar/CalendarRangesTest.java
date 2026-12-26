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

package dev.frostlake.functions.scalar;

import org.junit.jupiter.api.Test;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@link CalendarRanges} says of numbers what building the date or the time from them would: built, or refused. */
public class CalendarRangesTest {

    private static final int[] YEARS = {-1_000_000_000, -999_999_999, -400, -100, -4, -1, 0, 1, 4, 100, 400, 1900,
        2000, 2023, 2024, 2100, 9999, 999_999_999, 1_000_000_000, Integer.MAX_VALUE, Integer.MIN_VALUE};

    private static final int[] EDGES = {Integer.MIN_VALUE, -1, 0, 1, 12, 13, 23, 24, 28, 29, 30, 31, 32, 59, 60, 61,
        999_999_999, 1_000_000_000, Integer.MAX_VALUE};

    private static boolean builds(final int year, final int month, final int day) {
        try {
            LocalDate.of(year, month, day);
            return true;
        } catch (final DateTimeException refused) {
            return false;
        }
    }

    private static boolean builds(final int hour, final int minute, final int second, final int nano) {
        try {
            LocalTime.of(hour, minute, second, nano);
            return true;
        } catch (final DateTimeException refused) {
            return false;
        }
    }

    @Test
    public void aDateIsOneLocalDateBuilds() {
        for (final int year : YEARS) {
            for (int month = -1; month <= 14; month++) {
                for (int day = -1; day <= 33; day++) {
                    assertEquals(builds(year, month, day), CalendarRanges.isDate(year, month, day),
                        year + "-" + month + "-" + day);
                }
            }
            for (final int edge : EDGES) {
                assertEquals(builds(year, edge, 1), CalendarRanges.isDate(year, edge, 1), year + "-" + edge + "-1");
                assertEquals(builds(year, 1, edge), CalendarRanges.isDate(year, 1, edge), year + "-1-" + edge);
            }
        }
    }

    @Test
    public void aTimeIsOneLocalTimeBuilds() {
        for (final int hour : EDGES) {
            for (final int minute : EDGES) {
                for (final int second : EDGES) {
                    for (final int nano : EDGES) {
                        assertEquals(builds(hour, minute, second, nano), CalendarRanges.isTime(hour, minute, second, nano),
                            hour + ":" + minute + ":" + second + "." + nano);
                    }
                }
            }
        }
    }
}
