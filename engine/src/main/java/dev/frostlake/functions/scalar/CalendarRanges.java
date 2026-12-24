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

import java.time.Month;
import java.time.Year;
import java.time.chrono.IsoChronology;

/**
 * Whether numbers read out of a text name a calendar day or a time of day, asked before the value is built:
 * {@link java.time.LocalDate#of(int, int, int)} and {@link java.time.LocalTime#of(int, int, int, int)} refuse the
 * same numbers with an exception, which a reader of many texts must not pay for each one that names none.
 */
public final class CalendarRanges {

    /** The days every month has. */
    private static final int SHORTEST_MONTH = 28;

    private CalendarRanges() {
    }

    /**
     * Whether a year, a month and a day name a day of the proleptic ISO calendar.
     *
     * @param year  the proleptic year
     * @param month the month, 1 to 12 for one there is
     * @param day   the day of the month
     * @return whether {@code LocalDate.of(year, month, day)} builds a date
     */
    public static boolean isDate(final int year, final int month, final int day) {
        if (year < Year.MIN_VALUE || year > Year.MAX_VALUE || month < 1 || month > 12 || day < 1 || day > 31) {
            return false;
        }
        return day <= SHORTEST_MONTH || day <= Month.of(month).length(IsoChronology.INSTANCE.isLeapYear(year));
    }

    /**
     * Whether an hour, a minute, a second and a count of nanoseconds name a time of day.
     *
     * @param hour   the hour
     * @param minute the minute
     * @param second the second
     * @param nano   the nanoseconds of the second
     * @return whether {@code LocalTime.of(hour, minute, second, nano)} builds a time
     */
    public static boolean isTime(final int hour, final int minute, final int second, final int nano) {
        return hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59 && second >= 0 && second <= 59
            && nano >= 0 && nano <= 999_999_999;
    }
}
