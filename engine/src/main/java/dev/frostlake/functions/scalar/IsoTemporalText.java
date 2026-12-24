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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * The strict ISO-8601 readings of {@code java.time} — {@link LocalDate#parse(CharSequence)},
 * {@link LocalTime#parse(CharSequence)} and {@link LocalDateTime#parse(CharSequence)} — for a reader that tries
 * them before its other readings: each answers exactly the value the {@code java.time} method answers and
 * {@code null} for every text that method refuses, so a text in another spelling costs a scan of its characters
 * and no exception.
 *
 * <p>The texts read are {@code YYYY-MM-DD}, {@code HH:MI[:SS[.F]]} with a fraction of zero to nine digits (a
 * point alone reads as no fraction) and the two joined by a {@code T} of either case. A year is four digits; a
 * longer one, up to ten digits, needs its sign, a {@code +} needs more than four digits, and {@code -0000} is no
 * year. Every other field is two digits and must name a calendar day and a time of day: there is no hour 24.
 */
public final class IsoTemporalText {

    /** The digits of a year written without a sign, and the fewest a signed one has. */
    private static final int YEAR_DIGITS = 4;

    /** The most digits a signed year has. */
    private static final int MAX_YEAR_DIGITS = 10;

    /** The largest year there is, and the size of the smallest. */
    private static final long MAX_YEAR = 999_999_999L;

    /** The most digits of a fraction of a second. */
    private static final int FRACTION_DIGITS = 9;

    private IsoTemporalText() {
    }

    /**
     * The date {@link LocalDate#parse(CharSequence)} reads.
     *
     * @param text the text
     * @return the date, or null when that method refuses the text
     */
    public static LocalDate date(final String text) {
        final int[] pos = {0};
        final LocalDate date = dateAt(text, pos);
        return date != null && pos[0] == text.length() ? date : null;
    }

    /**
     * The time {@link LocalTime#parse(CharSequence)} reads.
     *
     * @param text the text
     * @return the time, or null when that method refuses the text
     */
    public static LocalTime time(final String text) {
        final int[] pos = {0};
        final LocalTime time = timeAt(text, pos);
        return time != null && pos[0] == text.length() ? time : null;
    }

    /**
     * The timestamp {@link LocalDateTime#parse(CharSequence)} reads.
     *
     * @param text the text
     * @return the timestamp, or null when that method refuses the text
     */
    public static LocalDateTime dateTime(final String text) {
        final int[] pos = {0};
        final LocalDate date = dateAt(text, pos);
        if (date == null || pos[0] >= text.length() || text.charAt(pos[0]) != 'T' && text.charAt(pos[0]) != 't') {
            return null;
        }
        pos[0]++;
        final LocalTime time = timeAt(text, pos);
        return time != null && pos[0] == text.length() ? LocalDateTime.of(date, time) : null;
    }

    /**
     * The time a formatter of the pattern {@code HH:mm} reads that {@link #time} does not: {@code 24:00}, the end of
     * the day, read as midnight.
     *
     * @param text the text
     * @return midnight for that text, or null
     */
    public static LocalTime endOfDay(final String text) {
        return "24:00".equals(text) ? LocalTime.MIDNIGHT : null;
    }

    /** The date at {@code pos}, stepping over it; null when no date stands there. */
    private static LocalDate dateAt(final String s, final int[] pos) {
        final int length = s.length();
        int i = pos[0];
        if (i >= length) {
            return null;
        }
        final boolean negative = s.charAt(i) == '-';
        final boolean positive = s.charAt(i) == '+';
        if (negative || positive) {
            i++;
        }
        final int yearStart = i;
        long year = 0;
        while (i < length && i - yearStart < MAX_YEAR_DIGITS && isDigit(s.charAt(i))) {
            year = year * 10 + (s.charAt(i) - '0');
            i++;
        }
        final int yearDigits = i - yearStart;
        if (yearDigits < YEAR_DIGITS || year > MAX_YEAR) {
            return null;
        }
        if (negative) {
            if (year == 0) {
                return null;
            }
            year = -year;
        } else if (positive ? yearDigits <= YEAR_DIGITS : yearDigits > YEAR_DIGITS) {
            return null;
        }
        if (i >= length || s.charAt(i) != '-') {
            return null;
        }
        final int month = twoDigits(s, i + 1);
        if (month < 0 || i + 3 >= length || s.charAt(i + 3) != '-') {
            return null;
        }
        final int day = twoDigits(s, i + 4);
        if (day < 0 || !CalendarRanges.isDate((int) year, month, day)) {
            return null;
        }
        pos[0] = i + 6;
        return LocalDate.of((int) year, month, day);
    }

    /** The time at {@code pos}, stepping over it; null when no time stands there. */
    private static LocalTime timeAt(final String s, final int[] pos) {
        final int length = s.length();
        int i = pos[0];
        final int hour = twoDigits(s, i);
        if (hour < 0 || i + 2 >= length || s.charAt(i + 2) != ':') {
            return null;
        }
        final int minute = twoDigits(s, i + 3);
        if (minute < 0) {
            return null;
        }
        i += 5;
        int second = 0;
        int nano = 0;
        if (i < length && s.charAt(i) == ':' && twoDigits(s, i + 1) >= 0) {
            second = twoDigits(s, i + 1);
            i += 3;
            if (i < length && s.charAt(i) == '.') {
                i++;
                final int fractionStart = i;
                while (i < length && i - fractionStart < FRACTION_DIGITS && isDigit(s.charAt(i))) {
                    nano = nano * 10 + (s.charAt(i) - '0');
                    i++;
                }
                for (int digits = i - fractionStart; digits < FRACTION_DIGITS; digits++) {
                    nano *= 10;
                }
            }
        }
        if (!CalendarRanges.isTime(hour, minute, second, nano)) {
            return null;
        }
        pos[0] = i;
        return LocalTime.of(hour, minute, second, nano);
    }

    /** The number two digits at {@code at} spell, or -1 when two digits do not stand there. */
    private static int twoDigits(final String s, final int at) {
        if (at + 2 > s.length() || !isDigit(s.charAt(at)) || !isDigit(s.charAt(at + 1))) {
            return -1;
        }
        return (s.charAt(at) - '0') * 10 + (s.charAt(at + 1) - '0');
    }

    private static boolean isDigit(final char c) {
        return c >= '0' && c <= '9';
    }
}
