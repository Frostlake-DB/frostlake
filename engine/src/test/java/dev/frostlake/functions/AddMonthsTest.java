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

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ADD_MONTHS preserves end-of-month (Snowflake): when the input is the last day of its month, the
 * result is the last day of the target month — so ADD_MONTHS('2016-02-29', 1) is 2016-03-31, not the
 * plain 2016-03-29. A non-month-end date is shifted normally. The result TYPE follows the input
 * (live-verified): a VARCHAR input is implicitly cast to TIMESTAMP_NTZ — ADD_MONTHS('2016-01-31', 1)
 * → 2016-02-29 00:00:00 — while a DATE input stays DATE and a TIMESTAMP input stays TIMESTAMP.
 */
public class AddMonthsTest extends BaseDatabaseTest {

    private Object q(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void nonMonthEndShiftsNormally() {
        assertEquals(LocalDateTime.of(2016, 2, 15, 0, 0), q("SELECT ADD_MONTHS('2016-01-15', 1)"));
    }

    @Test
    public void endOfMonthGoesToEndOfLongerMonth() {
        assertEquals(LocalDateTime.of(2016, 3, 31, 0, 0), q("SELECT ADD_MONTHS('2016-02-29', 1)"));
    }

    @Test
    public void endOfMonthGoesToEndOfShorterMonth() {
        assertEquals(LocalDateTime.of(2016, 4, 30, 0, 0), q("SELECT ADD_MONTHS('2016-03-31', 1)"));
    }

    @Test
    public void jan31ToLeapFebruary() {
        assertEquals(LocalDateTime.of(2016, 2, 29, 0, 0), q("SELECT ADD_MONTHS('2016-01-31', 1)"));
    }

    @Test
    public void negativeMonthsPreserveEndOfMonth() {
        assertEquals(LocalDateTime.of(2016, 1, 31, 0, 0), q("SELECT ADD_MONTHS('2016-02-29', -1)"));
    }

    @Test
    public void dateInputStaysDate() {
        // live: ADD_MONTHS('2016-01-31'::DATE, 1) is a DATE, not the TIMESTAMP_NTZ a bare string yields.
        assertEquals(LocalDate.of(2016, 2, 29), q("SELECT ADD_MONTHS('2016-01-31'::DATE, 1)"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and a text that is no number is no month count. */
    @Test
    public void argumentsAreCounted() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [ADD_MONTHS(CAST('2024-01-31' AS DATE))], expected 2, got 1",
            StatementAnswers.refusalOf(engine, "SELECT ADD_MONTHS('2024-01-31'::DATE)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [ADD_MONTHS(CAST('2024-01-31' AS DATE), 1, 2)] expected 2, got 3",
            StatementAnswers.refusalOf(engine, "SELECT ADD_MONTHS('2024-01-31'::DATE, 1, 2)"));
        assertEquals(
            "Numeric value 'a' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT ADD_MONTHS('2024-01-31'::DATE, 'a')"));
    }

    /** A NULL on either side answers NULL. */
    @Test
    public void aNullDateOrMonthCountAnswersNull() {
        assertEquals(
            "[null, null, null]",
            StatementAnswers.firstRowOf(engine, "SELECT ADD_MONTHS(NULL::DATE, 1), ADD_MONTHS('2024-01-31'::DATE, NULL::NUMBER), ADD_MONTHS(NULL::TIMESTAMP_NTZ, 1)").toString());
    }
}
