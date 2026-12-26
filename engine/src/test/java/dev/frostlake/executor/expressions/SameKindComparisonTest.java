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

package dev.frostlake.executor.expressions;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Two texts, two dates, two times and two timestamps without a zone compare as the texts they print as compare -
 * the rule {@link ExpressionArithmetic} ends on - and are compared by their values where that is the same answer:
 * every pair of a grid of values is equal exactly where its two texts are, and orders as its two texts do. The grid
 * holds years of five digits and years before 0, which print a sign and are left to the texts.
 */
public class SameKindComparisonTest {

    private static final int[] YEARS = {-1, 0, 1, 999, 1000, 1999, 2026, 9999, 10000, 12345};

    private static final LocalTime[] TIMES = {LocalTime.of(0, 0), LocalTime.of(0, 0, 0, 1), LocalTime.of(0, 0, 1),
        LocalTime.of(9, 59, 59, 999_999_999), LocalTime.of(10, 0), LocalTime.of(10, 0, 0, 500_000_000),
        LocalTime.of(10, 0, 0, 500_000_001), LocalTime.of(10, 0, 0, 499_999_999), LocalTime.of(10, 0, 30),
        LocalTime.of(10, 0, 30, 120_000_000), LocalTime.of(10, 0, 30, 123_456_000), LocalTime.of(10, 1),
        LocalTime.of(23, 59, 59), LocalTime.of(23, 59, 59, 999_000_000)};

    private static void assertAsTheirTexts(final List<? extends Object> values) {
        for (final Object left : values) {
            for (final Object right : values) {
                final String pair = left + " beside " + right;
                assertEquals(Boolean.valueOf(left.toString().equals(right.toString())),
                    Boolean.valueOf(ExpressionArithmetic.equals(left, right)), pair);
                assertEquals(Integer.signum(left.toString().compareTo(right.toString())),
                    Integer.signum(ExpressionArithmetic.compare(left, right)), pair);
            }
        }
    }

    @Test
    public void twoTimesCompareAsTheirTexts() {
        final List<LocalTime> times = new ArrayList<LocalTime>();
        for (final LocalTime time : TIMES) {
            times.add(time);
        }
        assertAsTheirTexts(times);
    }

    @Test
    public void twoDatesCompareAsTheirTexts() {
        final List<LocalDate> dates = new ArrayList<LocalDate>();
        for (final int year : YEARS) {
            dates.add(LocalDate.of(year, 1, 1));
            dates.add(LocalDate.of(year, 2, 28));
            dates.add(LocalDate.of(year, 10, 9));
            dates.add(LocalDate.of(year, 12, 31));
        }
        assertAsTheirTexts(dates);
    }

    @Test
    public void twoTimestampsCompareAsTheirTexts() {
        final List<LocalDateTime> timestamps = new ArrayList<LocalDateTime>();
        for (final int year : YEARS) {
            for (final LocalTime time : TIMES) {
                timestamps.add(LocalDateTime.of(LocalDate.of(year, 1, 1), time));
                timestamps.add(LocalDateTime.of(LocalDate.of(year, 12, 31), time));
            }
        }
        assertAsTheirTexts(timestamps);
    }

    @Test
    public void twoTextsCompareAsTheyAre() {
        final List<String> texts = new ArrayList<String>();
        for (final String text : new String[] {"", " ", "a", "A", "ab", "b", "10", "9", "2026-01-01", "2026-01-01T00:00",
            "1.0", "1", "true", "é", "z"}) {
            texts.add(text);
        }
        assertAsTheirTexts(texts);
        assertEquals(Integer.valueOf("ab".compareTo("b")), Integer.valueOf(ExpressionArithmetic.compare("ab", "b")));
    }
}
