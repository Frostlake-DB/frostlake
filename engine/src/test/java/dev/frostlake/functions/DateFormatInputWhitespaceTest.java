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
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whitespace inside a date or time text the format does not ask for (live-verified): it is skipped before a numeric
 * element - the two-digit year, month, day, hour, minute, second, an offset, and a four-digit year between a
 * separator and a separator or the end, and after an element that is no year, no MO and no month or day that read
 * whitespace and two digits; before a four-digit year only spaces are skipped, and with an element after it the
 * space counts in its four places - and refused before anything else, and a two-digit element after it reads one
 * digit first, taking the second only when the rest needs it or a day of the same field follows. A space of the
 * format matches a whole run of whitespace.
 */
public class DateFormatInputWhitespaceTest extends MeasuredCellsTestSupport {

    @Test
    public void whitespaceBeforeANumericElementIsSkipped() {
        assertCells(new String[][] {
            {"SELECT TO_TIME('10:00 5', 'HH24:MISS')::VARCHAR", "10:00:05"},
            {"SELECT TO_TIME('10:00  5', 'HH24:MISS')::VARCHAR", "10:00:05"},
            {"SELECT TO_TIME('10:00 05', 'HH24:MISS')::VARCHAR", "10:00:05"},
            {"SELECT TO_TIME('10: 00:05', 'HH24:MI:SS')::VARCHAR", "10:00:05"},
            {"SELECT TO_TIME('10' || CHR(9) || '5', 'HH24MI')::VARCHAR", "10:05:00"},
            {"SELECT TO_TIME('10:00' || CHR(10) || '5', 'HH24:MISS')::VARCHAR", "10:00:05"},
            {"SELECT TO_TIME('10:00' || CHR(13) || '5', 'HH24:MISS')::VARCHAR", "10:00:05"},
            {"SELECT TO_DATE('2020 05 03', 'YYYYMMDD')::VARCHAR", "2020-05-03"},
            {"SELECT TO_DATE('2020- 5-3', 'YYYY-MM-DD')::VARCHAR", "2020-05-03"},
            {"SELECT TO_DATE('01-15- 2020', 'MM-DD-YYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('01-15- 20', 'MM-DD-YY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('01/ 15/ 2020', 'MM/DD/YYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('01/15/ 20201', 'MM/DD/YYYY')::VARCHAR", "20201-01-15"},
            {"SELECT TO_TIMESTAMP('01/15/ 2020 10:00', 'MM/DD/YYYY HH24:MI')::VARCHAR", "2020-01-15 10:00:00.000"},
            {"SELECT TO_TIME('10:00 5PM', 'HH12:MISSAM')::VARCHAR", "22:00:05"},
            {"SELECT TO_TIMESTAMP('2020-05-03 10:00 5', 'YYYY-MM-DD HH24:MISS')::VARCHAR",
                "2020-05-03 10:00:05.000"},
            {"SELECT TO_TIMESTAMP_TZ('2020-01-15 10:00 +01', 'YYYY-MM-DD HH24:MITZH')::VARCHAR",
                "2020-01-15 10:00:00.000 +0100"},
            {"SELECT TRY_TO_TIME('10:00 5', 'HH24:MISS')::VARCHAR", "10:00:05"},
        });
    }

    @Test
    public void aTwoDigitElementAfterWhitespaceReadsOneDigitFirst() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('2020 115', 'YYYYMMDD')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('2020115', 'YYYYMMDD')::VARCHAR", "2020-11-05"},
            {"SELECT TO_DATE('2020 1115', 'YYYYMMDD')::VARCHAR", "2020-11-15"},
            {"SELECT TO_DATE('2020 111', 'YYYYMMDD')::VARCHAR", "2020-01-11"},
            {"SELECT TO_DATE('2020 11 5', 'YYYYMMDD')::VARCHAR", "2020-11-05"},
            {"SELECT TO_TIME('10 123', 'HH24MISS')::VARCHAR", "10:01:23"},
            {"SELECT TO_TIME('10 597', 'HH24MISS')::VARCHAR", "10:59:07"},
            {"SELECT TO_TIME('10 57', 'HH24MISS')::VARCHAR", "10:05:07"},
            {"SELECT TO_DATE('1 152020', 'MMDDYYYY')::VARCHAR", "52020-01-01"},
            {"SELECT TO_DATE('01- 115', 'MM-YYDD')::VARCHAR", "2011-01-05"},
            {"SELECT TO_DATE('2020 115', 'YYYY MMDD')::VARCHAR", "2020-11-05"},
            {"SELECT TO_DATE('2020 135', 'YYYYMMDD')::VARCHAR",
                "REFUSED Can't parse '2020 135' as date with format 'YYYYMMDD'"},
        });
    }

    @Test
    public void aSpaceOfTheFormatMatchesARunOfWhitespace() {
        assertCells(new String[][] {
            {"SELECT TO_TIME('10  5', 'HH24 MI')::VARCHAR", "10:05:00"},
            {"SELECT TO_TIME('10  PM', 'HH12 AM')::VARCHAR", "22:00:00"},
            {"SELECT TO_TIME('10:00' || CHR(9) || '5', 'HH24:MI SS')::VARCHAR", "10:00:05"},
            {"SELECT TO_DATE('2020  0115', 'YYYY MMDD')::VARCHAR", "2020-01-15"},
        });
    }

    @Test
    public void whitespaceBeforeAnythingElseIsRefused() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('2020 -05-03', 'YYYY-MM-DD')::VARCHAR",
                "REFUSED Can't parse '2020 -05-03' as date with format 'YYYY-MM-DD'"},
            {"SELECT TO_DATE('20 20-05-03', 'YYYY-MM-DD')::VARCHAR",
                "REFUSED Can't parse '20 20-05-03' as date with format 'YYYY-MM-DD'"},
            {"SELECT TO_DATE('2020 Jan 03', 'YYYYMONDD')::VARCHAR",
                "REFUSED Can't parse '2020 Jan 03' as date with format 'YYYYMONDD'"},
            {"SELECT TO_TIME('10 05 PM', 'HH12MIAM')::VARCHAR",
                "REFUSED Can't parse '10 05 PM' as time with format 'HH12MIAM'"},
            {"SELECT TO_TIME('10:00:05 3', 'HH24:MI:SSFF')::VARCHAR",
                "REFUSED Can't parse '10:00:05 3' as time with format 'HH24:MI:SSFF'"},
            {"SELECT TO_TIME('10:00:05. 3', 'HH24:MI:SS.FF')::VARCHAR",
                "REFUSED Can't parse '10:00:05. 3' as time with format 'HH24:MI:SS.FF'"},
            {"SELECT TO_DATE('01-15- -2020', 'MM-DD-UUUU')::VARCHAR",
                "REFUSED Can't parse '01-15- -2020' as date with format 'MM-DD-UUUU'"},
            {"SELECT TO_TIME('10:00 5', 'HH24:MI:SS')::VARCHAR",
                "REFUSED Can't parse '10:00 5' as time with format 'HH24:MI:SS'"},
            {"SELECT TO_TIME('10:00' || CHR(160) || '5', 'HH24:MISS')::VARCHAR",
                "REFUSED Can't parse '10:00" + (char) 160 + "5' as time with format 'HH24:MISS'"},
        });
    }

    @Test
    public void aLastFourDigitYearAfterAMonthOrDaySkipsWhitespace() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('15 2020', 'DDYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('5 2020', 'DDYYYY')::VARCHAR", "2020-01-05"},
            {"SELECT TO_DATE('01 2020', 'MMYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('1 2020', 'MMYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('01  2020', 'MMYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('Jan 2020', 'MONYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('15Jan 2020', 'DDMONYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('Jan15 2020', 'MONDDYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('Jan 1 2020', 'MONDDYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('01 5 2020', 'MMDDYYYY')::VARCHAR", "2020-01-05"},
            {"SELECT TO_DATE('01 1 2020', 'MMDDYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('15 1 2020', 'DDMMYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('0115 2020', 'MMDDYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('0115 202', 'MMDDYYYY')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('0115 20201', 'MMDDYYYY')::VARCHAR", "20201-01-15"},
            {"SELECT TO_DATE('01-15 2020', 'MM-DDYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('January 2020', 'MMMMYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('15  2020', 'DDYYYY')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('01 20', 'MMYYYY')::VARCHAR", "0020-01-01"},
            {"SELECT TO_DATE('Wed 2020', 'DYYYYY')::VARCHAR", "2020-01-01"},
            {"SELECT TO_TIMESTAMP('10 2020', 'HH24YYYY')::VARCHAR", "2020-01-01 10:00:00.000"},
            {"SELECT TO_TIMESTAMP('10:05 2020', 'HH24:MIYYYY')::VARCHAR", "2020-01-01 10:05:00.000"},
            {"SELECT TO_TIMESTAMP('10PM 2020', 'HH12AMYYYY')::VARCHAR", "2020-01-01 22:00:00.000"},
            {"SELECT TO_TIMESTAMP('10:00:00.5 2020', 'HH24:MI:SS.FFYYYY')::VARCHAR", "2020-01-01 10:00:00.500"},
            {"SELECT TO_TIMESTAMP_TZ('+01 2020', 'TZHYYYY')::VARCHAR", "2020-01-01 00:00:00.000 +0100"},
            {"SELECT TO_DATE('15 2020-01', 'DDYYYY-MM')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('15 202-01', 'DDYYYY-MM')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('15 20201-01', 'DDYYYY-MM')::VARCHAR", "20201-01-15"},
            {"SELECT TO_DATE('15 2020 01', 'DDYYYY MM')::VARCHAR", "2020-01-15"},
            {"SELECT TO_DATE('01 5 2020-01', 'MMDDYYYY-DD')::VARCHAR", "2020-01-01"},
        });
    }

    @Test
    public void aFourDigitYearBeforeAnElementCountsTheSpaceInItsWidth() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('01 202001', 'MMYYYYDD')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('01 202015', 'MMYYYYDD')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('01 2020015', 'MMYYYYDD')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('01 20201', 'MMYYYYDD')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('01 202010', 'MMYYYYDD')::VARCHAR", "0202-01-10"},
            {"SELECT TO_DATE('1 202001', 'MMYYYYDD')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('01- 202001', 'MM-YYYYDD')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('15 20201', 'DDYYYYMM')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('15 202012', 'DDYYYYMM')::VARCHAR", "0202-12-15"},
            {"SELECT TO_DATE('15 2021', 'DDYYYYMM')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('15 202001', 'DDYYYYMO')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('15 20201', 'DDYYYYDD')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('Jan 202015', 'MONYYYYDD')::VARCHAR", "0202-01-15"},
            {"SELECT TO_DATE('01 202Jan', 'MMYYYYMON')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('01 5 202001', 'MMDDYYYYMM')::VARCHAR", "0202-01-05"},
            {"SELECT TO_DATE('01 202001', 'MMYYYYD')::VARCHAR", "0202-01-01"},
            {"SELECT TO_DATE('15 202001 ', 'DDYYYYMM ')::VARCHAR", "0202-01-15"},
            {"SELECT TO_TIMESTAMP('15 2020110', 'DDYYYYMMHH24')::VARCHAR", "0202-01-15 10:00:00.000"},
            {"SELECT TO_TIMESTAMP('15 202001 10', 'DDYYYYMM HH24')::VARCHAR", "0202-01-15 10:00:00.000"},
            {"SELECT TO_TIMESTAMP('01 202010', 'MMYYYYHH24')::VARCHAR", "0202-01-01 10:00:00.000"},
            {"SELECT TO_TIMESTAMP('10PM 202001', 'HH12AMYYYYMM')::VARCHAR", "0202-01-01 22:00:00.000"},
            {"SELECT TO_DATE('10 202001', 'HH24YYYYMM')::VARCHAR", "0202-01-01"},
        });
        assertRefused("01 202001", "MMYYYYMON");
        assertRefused("01  202001", "MMYYYYDD");
        assertRefused("01 2020 01", "MMYYYYDD");
        assertRefused("01 1999001", "MMYYYYDD");
        assertRefused("01 199901", "MMYYYYDD");
        assertRefused("01 20200", "MMYYYYDD");
        assertRefused("01 2020", "MMYYYYDD");
        assertRefused("01 2020123", "MMYYYYDD");
        assertRefused("01 2a2001", "MMYYYYDD");
        assertRefused("01 202001", "MOYYYYDD");
        assertRefused("15 20201 ", "DDYYYYMM");
        assertRefused("01 2020015 ", "MMYYYYDD");
        assertRefused("01 202001", "MMYYYYDD ");
    }

    @Test
    public void aDayBeforeADayReadsTwoDigitsAfterWhitespace() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('2020 123', 'YYYYDDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('2020-01- 123', 'YYYY-MM-DDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('2020123', 'YYYYDDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('2020 1 23', 'YYYYDDD')::VARCHAR", "2020-01-23"},
            {"SELECT TO_DATE('2020 12 3', 'YYYYDDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('2020 0123', 'YYYYDDD')::VARCHAR", "2020-01-23"},
            {"SELECT TO_DATE('2020 1223', 'YYYYDDD')::VARCHAR", "2020-01-23"},
            {"SELECT TO_DATE('2020-01- 1 3', 'YYYY-MM-DDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('2020 123', 'YYYYDDDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('202013', 'YYYYDDD')::VARCHAR", "2020-01-13"},
            {"SELECT TO_DATE('2020-01-13', 'YYYY-MM-DDD')::VARCHAR", "2020-01-13"},
            {"SELECT TO_DATE('2020 13', 'YYYYDDD')::VARCHAR", "2020-01-13"},
            {"SELECT TO_DATE('2020 03', 'YYYYDDD')::VARCHAR", "2020-01-03"},
            {"SELECT TO_DATE('2020 1', 'YYYYDDD')::VARCHAR", "2020-01-01"},
            {"SELECT TO_DATE('2020- 13', 'YYYY-DDD')::VARCHAR", "2020-01-13"},
        });
        assertRefused("2020 123", "YYYYDD D");
        assertRefused("2020 0", "YYYYDDD");
        assertRefused("2020-01-", "YYYY-MM-DDD");
    }

    @Test
    public void aFourDigitYearAfterWhitespaceIsRefusedAfterAWideMonthOrDay() {
        assertRefused("01 15 2020", "MMDDYYYY");
        assertRefused("01 05 2020", "MMDDYYYY");
        assertRefused("1 15 2020", "MMDDYYYY");
        assertRefused("01 15  2020", "MMDDYYYY");
        assertRefused("01 15 2020 ", "MMDDYYYY");
        assertRefused("15 01 2020", "DDMMYYYY");
        assertRefused("Jan 15 2020", "MONDDYYYY");
        assertRefused("15 2020 01", "DDYYYYMM");
        assertRefused("20 2020", "YYYYYY");
        assertRefused("2020 2020", "YYYYYYYY");
        assertRefused("01-15- 2020 ", "MM-DD-YYYY");
        assertRefused("1- 15 2020", "MM-DDYYYY");
        assertRefused("01 15 2020-01", "MMDDYYYY-DD");
        assertRefused("01 2020", "MOYYYY");
        assertRefused("15 2020 ", "DDYYYY");
    }

    @Test
    public void onlySpacesAreSkippedBeforeAFourDigitYear() {
        assertRefusedSql("TO_DATE('15' || CHR(9) || '2020', 'DDYYYY')", "15\t2020", "DDYYYY");
        assertRefusedSql("TO_DATE('15' || CHR(10) || '2020', 'DDYYYY')", "15\n2020", "DDYYYY");
        assertRefusedSql("TO_DATE('Jan' || CHR(9) || '2020', 'MONYYYY')", "Jan\t2020", "MONYYYY");
        assertRefusedSql("TO_DATE('01' || CHR(13) || '2020', 'MMYYYY')", "01\r2020", "MMYYYY");
        assertRefusedSql("TO_DATE('01' || CHR(9) || '202001', 'MMYYYYDD')", "01\t202001", "MMYYYYDD");
        assertRefusedSql("TO_DATE('01-15-' || CHR(9) || '2020', 'MM-DD-YYYY')", "01-15-\t2020", "MM-DD-YYYY");
    }

    @Test
    public void aSpaceAfterTwoYearDigitsEndsAYearOfFourPlaces() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('01 20 20', 'MMYYYYDD')", "0020-01-20"},
            {"SELECT TO_DATE('01 20 05', 'MMYYYYDD')", "0020-01-05"},
            {"SELECT TO_DATE('0120 20', 'MMYYYYDD')", "0020-01-20"},
        });
    }

    /** With a weekday and no day the date is the first such weekday of the month. */
    @Test
    public void aWeekdayWithoutADayIsTheFirstOfItsMonth() {
        assertCells(new String[][] {
            {"SELECT TO_DATE('Mon 202001', 'DYYYYYMM')", "0202-01-04"},
            {"SELECT TO_DATE('Tue 202001', 'DYYYYYMM')", "0202-01-05"},
            {"SELECT TO_DATE('Mon 2020-01', 'DY YYYY-MM')", "2020-01-06"},
            {"SELECT TO_DATE('Mon', 'DY')", "1970-01-05"},
            {"SELECT TO_DATE('Wed 2020-01', 'DY YYYY-MM')", "2020-01-01"},
            {"SELECT TO_DATE('Tue 2020-01-20', 'DY YYYY-MM-DD')", "2020-01-20"},
            {"SELECT TO_TIMESTAMP_NTZ('Mon 202001 05', 'DYYYYYMM HH24')::VARCHAR", "0202-01-04 05:00:00.000"},
        });
    }

    private void assertRefusedSql(final String call, final String text, final String format) {
        final String sql = "SELECT " + call;
        final RuntimeException refusal = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        });
        final String expected = "Can't parse '" + text.replace("\\t", "\t").replace("\\n", "\n")
            .replace("\\r", "\r") + "' as date with format '" + format + "'";
        assertTrue(String.valueOf(refusal.getMessage()).contains(expected), sql + " -> " + refusal.getMessage());
    }

    private void assertRefused(final String text, final String format) {
        final String sql = "SELECT TO_DATE('" + text + "', '" + format + "')";
        final RuntimeException refusal = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        });
        final String expected = "Can't parse '" + text + "' as date with format '" + format + "'";
        assertTrue(String.valueOf(refusal.getMessage()).contains(expected), sql + " -> " + refusal.getMessage());
    }
}
