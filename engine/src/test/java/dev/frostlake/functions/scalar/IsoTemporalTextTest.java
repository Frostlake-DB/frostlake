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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link IsoTemporalText} answers what {@code java.time}'s strict ISO parsers answer, with null where they throw:
 * the same value for every text they read and null for every text they refuse.
 */
public class IsoTemporalTextTest {

    private static final String[] TEXTS = {
        "2025-03-01", "2025-03-01T12:34", "2025-03-01T12:34:56", "2025-03-01T12:34:56.789", "2025-03-01t12:34:56",
        "2025-03-01T12:34:56.", "2025-03-01T12:34:56.123456789", "2025-03-01T12:34:56.1234567890", "2025-03-01 12:34:56",
        "2025-03-01T12:34:56Z", "2025-03-01T12:34:56+02:00", "2025-03-01T12", "2025-03-01T12:", "2025-03-01T12:34:",
        "2025-03-01T12:34:5", "2025-03-01T12:34.5", "2025-03-01T24:00", "2025-03-01T23:59:60", "2025-03-01T12:60",
        "2024-02-29", "2023-02-29", "2024-02-30", "2024-04-31", "2024-13-01", "2024-00-10", "2024-01-00", "2024-1-01",
        "2024-01-1", "0000-01-01", "0001-01-01", "9999-12-31", "10000-01-01", "+10000-01-01", "-10000-01-01",
        "+2025-03-01", "-2025-03-01", "-0000-01-01", "-0001-01-01", "+999999999-12-31", "-999999999-01-01",
        "+1000000000-01-01", "-1000000000-01-01", "+9999999999-01-01", "+99999999999-01-01", "123-01-01", "2025-03-01T",
        "T12:34", "", "-", "+", "2025", "2025-03", "2025-03-", "2025-03-01-", "2025-03-01TT12:34", "2025-03-01T12:34 ",
        " 2025-03-01", "2025-03-0\u0661", "\u0662\u0660\u0662\u0665-03-01", "2025\u201303-01",
        "12:34", "12:34:56", "12:34:56.", "12:34:56.7", "12:34:56.123456789", "12:34:56.1234567890", "00:00", "23:59:59",
        "24:00", "24:00:00", "24:01", "23:60", "1:30", "01:3", "12:34:5", "12:34:", "12:34.5", "12:34:56 ", "12-34",
        "12:34:56Z", "12:34 AM", "\uff11\uff12:34", "99:99",
    };

    private static final String ALPHABET = "0123456789012345678901234567890123456789---:::..Tt+ Z";

    private static LocalDate jdkDate(final String text) {
        try {
            return LocalDate.parse(text);
        } catch (final DateTimeParseException refused) {
            return null;
        }
    }

    private static LocalTime jdkTime(final String text) {
        try {
            return LocalTime.parse(text);
        } catch (final DateTimeParseException refused) {
            return null;
        }
    }

    private static LocalDateTime jdkDateTime(final String text) {
        try {
            return LocalDateTime.parse(text);
        } catch (final DateTimeParseException refused) {
            return null;
        }
    }

    private static LocalTime jdkHourMinute(final String text) {
        try {
            return LocalTime.parse(text, DateTimeFormatter.ofPattern("HH:mm"));
        } catch (final DateTimeParseException refused) {
            return null;
        }
    }

    private static void sameAsJavaTime(final String text) {
        assertEquals(jdkDate(text), IsoTemporalText.date(text), text);
        assertEquals(jdkTime(text), IsoTemporalText.time(text), text);
        assertEquals(jdkDateTime(text), IsoTemporalText.dateTime(text), text);
        final LocalTime time = IsoTemporalText.time(text);
        assertEquals(jdkTime(text) != null ? jdkTime(text) : jdkHourMinute(text),
            time != null ? time : IsoTemporalText.endOfDay(text), text);
    }

    @Test
    public void theIsoFormsAreReadAndEveryOtherTextIsNull() {
        assertEquals(LocalDate.of(2025, 3, 1), IsoTemporalText.date("2025-03-01"));
        assertEquals(LocalDate.of(-1, 1, 1), IsoTemporalText.date("-0001-01-01"));
        assertEquals(LocalDate.of(10000, 1, 1), IsoTemporalText.date("+10000-01-01"));
        assertNull(IsoTemporalText.date("10000-01-01"), "a year of more than four digits needs its sign");
        assertNull(IsoTemporalText.date("+2025-03-01"), "a plus needs more than four digits");
        assertNull(IsoTemporalText.date("-0000-01-01"), "minus zero is no year");
        assertNull(IsoTemporalText.date("2023-02-29"));
        assertEquals(LocalDateTime.of(2025, 3, 1, 12, 34, 56, 789_000_000), IsoTemporalText.dateTime("2025-03-01T12:34:56.789"));
        assertEquals(LocalDateTime.of(2025, 3, 1, 12, 34), IsoTemporalText.dateTime("2025-03-01t12:34"));
        assertEquals(LocalDateTime.of(2025, 3, 1, 12, 34, 56), IsoTemporalText.dateTime("2025-03-01T12:34:56."),
            "a point alone is no fraction");
        assertNull(IsoTemporalText.dateTime("2025-03-01 12:34:56"), "a blank is no T");
        assertNull(IsoTemporalText.dateTime("2025-03-01T12:34:56Z"));
        assertNull(IsoTemporalText.dateTime("2025-03-01T24:00"));
        assertEquals(LocalTime.of(12, 34, 56, 700_000_000), IsoTemporalText.time("12:34:56.7"));
        assertNull(IsoTemporalText.time("1:30"));
        assertNull(IsoTemporalText.time("24:00"));
        assertEquals(LocalTime.MIDNIGHT, IsoTemporalText.endOfDay("24:00"));
        assertNull(IsoTemporalText.endOfDay("24:01"));
        assertNull(IsoTemporalText.endOfDay("24:00:00"));
    }

    @Test
    public void everyTextReadsAsJavaTimeReadsIt() {
        for (final String text : TEXTS) {
            sameAsJavaTime(text);
        }
    }

    @Test
    public void textsOneChangeAwayFromAFormReadAsJavaTimeReadsThem() {
        final Random random = new Random(20261224L);
        for (int i = 0; i < 120_000; i++) {
            final StringBuilder text = new StringBuilder(TEXTS[random.nextInt(TEXTS.length)]);
            final int changes = 1 + random.nextInt(2);
            for (int change = 0; change < changes; change++) {
                final int at = text.length() == 0 ? 0 : random.nextInt(text.length() + 1);
                final char c = ALPHABET.charAt(random.nextInt(ALPHABET.length()));
                final int kind = random.nextInt(4);
                if (kind == 0 && at < text.length()) {
                    text.deleteCharAt(at);
                } else if (kind == 1) {
                    text.insert(at, c);
                } else if (kind == 2 && at < text.length()) {
                    text.setCharAt(at, c);
                } else if (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') {
                    text.setCharAt(at, (char) ('0' + random.nextInt(10)));
                }
            }
            sameAsJavaTime(text.toString());
        }
    }

    @Test
    public void textsOfTheFormsCharactersReadAsJavaTimeReadsThem() {
        final Random random = new Random(20261225L);
        for (int i = 0; i < 80_000; i++) {
            final StringBuilder text = new StringBuilder();
            final int length = random.nextInt(22);
            for (int j = 0; j < length; j++) {
                text.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
            }
            sameAsJavaTime(text.toString());
        }
    }
}
