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

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.TextStyle;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalAdjusters;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads a string against an explicit Snowflake date/time format model — TO_DATE / TO_TIME /
 * TO_TIMESTAMP* with a format argument — the way the account does, and refuses the way it does:
 * {@code Can't parse '<input>' as date|time|timestamp with format '<format>'}, both echoed verbatim
 * (the input with its own spaces, the format with its quotes). The TRY_ spellings turn that into
 * NULL. Formatting stays with {@link SnowflakeDateFormat}; both read the same {@link FormatPiece}s.
 *
 * <p>The account's reader is a backtracking scan, not a pattern match (live-verified throughout):
 * <ul>
 *   <li>a two-digit element reads two digits when its field holds them and one otherwise, and gives no
 *       digit back when the rest cannot match — '1152020' under MMDDYYYY is November 5th 2020, and so is
 *       '2020115' under YYYYMMDD, where '1234' under HH24MISS and '2020-01-15' under YYYY-MM-DD HH24 are
 *       refused — while a four-digit year also reads three or five digits when a separator follows
 *       ('202-01-15' is 0202-01-15, '20201-01-15' is 20201-01-15); a two-digit year is 1970–2069;</li>
 *   <li>the elements match case-insensitively ('yyyy-mm-dd' is 'YYYY-MM-DD'), and so do the texts:
 *       'jAN' and 'January' under MON, 'Jan' under MMMM, 'pm';</li>
 *   <li>a missing field is 1970-01-01 00:00:00 — TO_DATE('15', 'DD') is 1970-01-15, TO_DATE('', '')
 *       is 1970-01-01, TO_TIMESTAMP('10:00:00', 'HH24:MI:SS') is on the epoch day;</li>
 *   <li>a value its field cannot hold is a refusal — month 13, February 30th, hour 24, second 60, a
 *       13 under HH12, a signed year;</li>
 *   <li>PM adds twelve to an hour below twelve under HH24 and HH12 alike, AM turns a twelve under
 *       HH12 into zero and leaves HH24 alone, and HH12 without AM/PM is the hour as written;</li>
 *   <li>FF reads any number of fraction digits and keeps the first nine — FF3 is a display width,
 *       not a parse width; a point before it may be left out with the fraction ('10:00:00' under
 *       HH24:MI:SS.FF), where a colon may not;</li>
 *   <li>a day name under DY is read and ignored beside a day ('Mon 2020-01-15' is a Wednesday); where no day is
 *       read it is the first such weekday of the month ('Tue 202001' under DYYYYYMM is 0202-01-05);</li>
 *   <li>TZH / TZHTZM / TZH:TZM read a signed offset or Z; TZD reads a standard-time abbreviation;</li>
 *   <li>a space in the model is optional in the input except at the very end, where it is required,
 *       and where leaving it out would split a run of digits ('1000' is no HH24 MI); inside the input it
 *       matches a whole run of whitespace (space, tab, line breaks);</li>
 *   <li>the input's own leading and trailing spaces are forgiven; inner whitespace the model does not
 *       ask for is skipped before a numeric element - the two-digit year, month, day, hour, minute,
 *       second and an offset, a four-digit year by its own rules (spaces only, and with an element after it
 *       counting the space in its four places: '15 2020' under DDYYYY is 2020-01-15, '01 202001' under
 *       MMYYYYDD 0202-01-01, '01 20 20' and '0120 20' 0020-01-20), not UUUU or FF - and nowhere else ('10:00 5' is
 *       10:00:05 under HH24:MISS, '2020 -01' is no YYYY-MM); a two-digit element after such whitespace
 *       reads one digit first and takes the second only when the rest needs it ('2020 115' under YYYYMMDD is
 *       January 15th), unless the element after it reads the same field;</li>
 *   <li>a repeated element keeps the last value.</li>
 * </ul>
 */
public final class SnowflakeDateParser {
    private static final int PIECES_CACHE_CAPACITY = 256;
    private static final Map<String, List<FormatPiece>> PIECES_CACHE = new ConcurrentHashMap<>();

    private static final String YEAR = "YEAR";
    private static final String MONTH = "MONTH";
    private static final String DAY = "DAY";
    private static final String HOUR = "HOUR";
    private static final String HOUR12 = "HOUR12";
    private static final String MINUTE = "MINUTE";
    private static final String SECOND = "SECOND";
    private static final String NANO = "NANO";
    private static final String MERIDIEM = "MERIDIEM";
    private static final String OFFSET = "OFFSET";
    private static final String WEEKDAY = "WEEKDAY";

    // The natural width first, then shorter, then longer: '20201-01-15' is year 20201 only after the
    // four-, three-, two- and one-digit readings have failed against the separator. A year that
    // another element follows directly is four digits and nothing else: '1631711999' under YYYYMMDD
    // is refused rather than read as the year 16317119.
    private static final int[] YEAR_WIDTHS = {4, 3, 2, 1, 5, 6, 7, 8, 9};
    private static final int[] ADJACENT_YEAR_WIDTHS = {4};
    private static final int[] TWO_DIGIT_WIDTHS = {2, 1};
    // After input whitespace the model did not ask for, a two-digit element tries one digit first and gives
    // the second back freely: '2020 115' under YYYYMMDD is January 15th, '10 597' under HH24MISS is 10:59:07.
    private static final int[] SPACED_TWO_DIGIT_WIDTHS = {1, 2};

    private final List<FormatPiece> pieces;
    private final String input;
    private final Map<String, Integer> fields = new HashMap<>();
    // Per piece: whether the numeric element there skipped whitespace and then read two digits.
    private final boolean[] widened;
    // Per piece: whether the four-digit year there was read from a space and the three digits after it.
    private final boolean[] windowed;
    private String zone;
    private TemporalAccessor result;

    // Whether this is the second reading, of the input with its own leading and trailing whitespace taken off.
    private final boolean trimmed;

    private SnowflakeDateParser(final List<FormatPiece> pieces, final String input, final boolean trimmed) {
        this.pieces = pieces;
        this.input = input;
        this.trimmed = trimmed;
        this.widened = new boolean[pieces.size()];
        this.windowed = new boolean[pieces.size()];
    }

    /**
     * The input read against the model: a {@link LocalDateTime}, or an {@link java.time.OffsetDateTime}
     * when the model read an offset or a zone abbreviation - a {@link java.time.ZonedDateTime} at a
     * {@link WideOffsetZone} for an offset wider than a zone offset holds.
     *
     * @param input the text as given, echoed verbatim in the refusal
     * @param format the Snowflake format model, echoed verbatim in the refusal
     * @param kind the word the refusal uses for the target: date, time or timestamp
     * @return the value the model read
     * @throws RuntimeException when the input does not match the model
     */
    public static TemporalAccessor parse(final String input, final String format, final String kind) {
        TemporalAccessor parsed = attempt(input, format, false);
        if (parsed == null && !input.trim().equals(input)) {
            parsed = attempt(input.trim(), format, true);
        }
        if (parsed == null) {
            throw new RuntimeException(
                "Can't parse '" + input + "' as " + kind + " with format '" + format + "'");
        }
        return parsed;
    }

    private static TemporalAccessor attempt(final String text, final String format, final boolean trimmed) {
        final SnowflakeDateParser parser = new SnowflakeDateParser(piecesOf(format), text, trimmed);
        return parser.parseFrom(0, 0) ? parser.result : null;
    }

    // Format strings are query constants but the scan would run per ROW; the pieces are immutable.
    private static List<FormatPiece> piecesOf(final String format) {
        final List<FormatPiece> existing = PIECES_CACHE.get(format);
        if (existing != null) {
            return existing;
        }
        final List<FormatPiece> scanned = SnowflakeDateFormat.pieces(format);
        if (PIECES_CACHE.size() >= PIECES_CACHE_CAPACITY) {
            final Iterator<String> it = PIECES_CACHE.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        PIECES_CACHE.put(format, scanned);
        return scanned;
    }

    /** Matches the pieces from {@code index} on against the input from {@code pos} on, backtracking. */
    private boolean parseFrom(final int index, final int pos) {
        if (index == pieces.size()) {
            return pos == input.length() && assemble();
        }
        final FormatPiece piece = pieces.get(index);
        if (!piece.isElement()) {
            if (parseLiteral(piece.literal(), index, pos)) {
                return true;
            }
            // A fraction's point and its digits are left out together: '10:00:00' reads under HH24:MI:SS.FF as
            // 10:00:00, where the point alone after another separator is still required (live-verified).
            return ".".equals(piece.literal()) && index + 1 < pieces.size() && pieces.get(index + 1).isElement()
                && pieces.get(index + 1).element().startsWith("FF") && parseFrom(index + 2, pos);
        }
        final String element = piece.element();
        switch (element) {
            case "UUUU":
                return parseSignedYear(index, pos);
            case "YYYY":
                return parseFourDigitYear(index, pos);
            case "YY":
            case "Y":
                return parseTwoDigitYear(index, pos);
            case "MM":
            case "MO":
                return parseNumber(MONTH, TWO_DIGIT_WIDTHS, 1, 12, index, pos);
            case "DD":
                return parseNumber(DAY, TWO_DIGIT_WIDTHS, 1, 31, index, pos);
            case "D":
                // A last D after a DD may read nothing: '202013' under YYYYDDD is January 13th.
                return parseNumber(DAY, TWO_DIGIT_WIDTHS, 1, 31, index, pos)
                    || index > 0 && index == pieces.size() - 1 && "DD".equals(pieces.get(index - 1).element())
                    && parseFrom(index + 1, pos);
            case "HH24":
            case "H24":
            case "HH":
            case "H":
                return parseNumber(HOUR, TWO_DIGIT_WIDTHS, 0, 23, index, pos);
            case "HH12":
            case "H12":
                return parseNumber(HOUR12, TWO_DIGIT_WIDTHS, 0, 12, index, pos);
            case "MI":
            case "ME":
                return parseNumber(MINUTE, TWO_DIGIT_WIDTHS, 0, 59, index, pos);
            case "SS":
            case "S":
                return parseNumber(SECOND, TWO_DIGIT_WIDTHS, 0, 59, index, pos);
            case "MON":
            case "MMMM":
                return parseMonthName(index, pos);
            case "DY":
                return parseDayName(index, pos);
            case "AM":
            case "PM":
                return parseMeridiem(index, pos);
            case "P":
                return parseMeridiemLetter(index, pos);
            case "TZH:TZM":
            case "TZHTZM":
            case "TZH":
                return parseOffset(index, pos);
            case "TZD":
                return parseZoneName(index, pos);
            default:
                return element.startsWith("FF") && parseFraction(index, pos);
        }
    }

    private boolean elementFollows(final int index) {
        return index + 1 < pieces.size() && pieces.get(index + 1).isElement();
    }

    private boolean parseLiteral(final String literal, final int index, final int pos) {
        int at = pos;
        for (int i = 0; i < literal.length(); i++) {
            final char expected = literal.charAt(i);
            final boolean trailing = index == pieces.size() - 1 && i == literal.length() - 1;
            if (expected == ' ' && !trailing) {
                final int after = skipBlanks(at);
                if (after > at) {
                    at = after;
                } else if (splitsDigits(at)) {
                    // A space left out never splits a run of digits: '1000' is no HH24 MI.
                    return false;
                }
                continue;
            }
            if (at >= input.length() || input.charAt(at) != expected) {
                return false;
            }
            at++;
        }
        return parseFrom(index + 1, at);
    }

    private boolean parseNumber(final String key, final int[] givenWidths, final int min, final int max,
                                final int index, final int at) {
        final boolean afterWindow = index > 0 && windowed[index - 1];
        final int pos = !afterWindow && skipsBlanksBefore(key, index) ? skipBlanks(at) : at;
        final int digits = digitRun(pos);
        final int[] widths;
        if (afterWindow) {
            widths = new int[Math.min(digits, 9)];
            for (int i = 0; i < widths.length; i++) {
                widths[i] = i + 1;
            }
        } else if (pos > at && givenWidths == TWO_DIGIT_WIDTHS && !sameFieldFollows(key, index)) {
            widths = SPACED_TWO_DIGIT_WIDTHS;
        } else {
            widths = givenWidths;
        }
        for (final int width : widths) {
            if (width > digits) {
                continue;
            }
            final int value = Integer.parseInt(input.substring(pos, pos + width));
            if (value >= min && value <= max) {
                widened[index] = pos > at && width == 2;
                final boolean read = tryField(key, value, index, pos + width);
                widened[index] = false;
                if (read) {
                    return true;
                }
                if (widths == TWO_DIGIT_WIDTHS) {
                    // A two-digit element keeps the first reading its field holds and gives no digit back to
                    // what follows: '1234' is no HH24MISS, '2020-01-15' no YYYY-MM-DD HH24.
                    return false;
                }
            }
        }
        return false;
    }

    /** Whether the input's characters either side of a position are both digits. */
    private boolean splitsDigits(final int pos) {
        return pos > 0 && pos < input.length() && Character.isDigit(input.charAt(pos - 1))
            && Character.isDigit(input.charAt(pos));
    }

    /**
     * The UUUU element: the proleptic year, its sign optional ({@code -0044}, {@code +0044}, {@code -44}) and
     * every digit that follows read as the year, so a UUUU with another number directly after it never
     * matches ('UUUUMMDD' reads nothing) (live-verified).
     */
    private boolean parseSignedYear(final int index, final int pos) {
        final boolean signed = pos < input.length() && (input.charAt(pos) == '-' || input.charAt(pos) == '+');
        final int start = signed ? pos + 1 : pos;
        final int digits = digitRun(start);
        if (digits == 0 || digits > 9) {
            return false;
        }
        final int magnitude = Integer.parseInt(input.substring(start, start + digits));
        final int year = signed && input.charAt(pos) == '-' ? -magnitude : magnitude;
        return tryField(YEAR, year, index, start + digits);
    }

    private boolean parseTwoDigitYear(final int index, final int at) {
        final int pos = skipsBlanksBefore(YEAR, index) ? skipBlanks(at) : at;
        final int digits = digitRun(pos);
        for (final int width : TWO_DIGIT_WIDTHS) {
            if (width > digits) {
                continue;
            }
            final int value = Integer.parseInt(input.substring(pos, pos + width));
            if (tryField(YEAR, value >= 70 ? 1900 + value : 2000 + value, index, pos + width)) {
                return true;
            }
        }
        return false;
    }

    private boolean parseFraction(final int index, final int pos) {
        final int digits = digitRun(pos);
        final StringBuilder nanos = new StringBuilder(input.substring(pos, pos + Math.min(digits, 9)));
        while (nanos.length() < 9) {
            nanos.append('0');
        }
        return tryField(NANO, Integer.parseInt(nanos.toString()), index, pos + digits);
    }

    private boolean parseMonthName(final int index, final int pos) {
        for (final TextStyle style : new TextStyle[] {TextStyle.FULL, TextStyle.SHORT}) {
            for (final Month month : Month.values()) {
                final String name = month.getDisplayName(style, Locale.US);
                if (input.regionMatches(true, pos, name, 0, name.length())
                        && tryField(MONTH, month.getValue(), index, pos + name.length())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean parseDayName(final int index, final int pos) {
        for (final TextStyle style : new TextStyle[] {TextStyle.FULL, TextStyle.SHORT}) {
            for (final DayOfWeek day : DayOfWeek.values()) {
                final String name = day.getDisplayName(style, Locale.US);
                if (input.regionMatches(true, pos, name, 0, name.length())
                        && tryField(WEEKDAY, day.getValue(), index, pos + name.length())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean parseMeridiem(final int index, final int pos) {
        if (input.regionMatches(true, pos, "AM", 0, 2)) {
            return tryField(MERIDIEM, 0, index, pos + 2);
        }
        if (input.regionMatches(true, pos, "PM", 0, 2)) {
            return tryField(MERIDIEM, 1, index, pos + 2);
        }
        return false;
    }

    /** The meridiem's letter, as P reads it: A or P, in either case (live-verified: '5:08 P' is 17:08). */
    private boolean parseMeridiemLetter(final int index, final int pos) {
        if (pos >= input.length()) {
            return false;
        }
        final char letter = Character.toUpperCase(input.charAt(pos));
        if (letter == 'A') {
            return tryField(MERIDIEM, 0, index, pos + 1);
        }
        return letter == 'P' && tryField(MERIDIEM, 1, index, pos + 1);
    }

    private boolean parseOffset(final int index, final int at) {
        final int pos = skipBlanks(at);
        if (pos < input.length() && (input.charAt(pos) == 'Z' || input.charAt(pos) == 'z')) {
            return tryField(OFFSET, 0, index, pos + 1);
        }
        if (pos >= input.length() || (input.charAt(pos) != '+' && input.charAt(pos) != '-')) {
            return false;
        }
        final int sign = input.charAt(pos) == '-' ? -1 : 1;
        int next = pos + 1;
        if (digitRun(next) < 2) {
            return false;
        }
        final int hours = Integer.parseInt(input.substring(next, next + 2));
        next += 2;
        int minutes = 0;
        final int afterColon = next < input.length() && input.charAt(next) == ':' ? next + 1 : next;
        if (digitRun(afterColon) >= 2) {
            minutes = Integer.parseInt(input.substring(afterColon, afterColon + 2));
            next = afterColon + 2;
        }
        if (minutes > 59) {
            return false;
        }
        return tryField(OFFSET, sign * (hours * 3600 + minutes * 60), index, next);
    }

    private boolean parseZoneName(final int index, final int pos) {
        int at = pos;
        while (at < input.length() && Character.isLetter(input.charAt(at))) {
            at++;
        }
        if (at == pos) {
            return false;
        }
        final String name = input.substring(pos, at).toUpperCase(Locale.ROOT);
        final String id = "Z".equals(name) || "UTC".equals(name) || "GMT".equals(name)
            ? "UTC" : ZoneId.SHORT_IDS.get(name);
        if (id == null) {
            return false;
        }
        final String previous = zone;
        zone = id;
        if (parseFrom(index + 1, at)) {
            return true;
        }
        zone = previous;
        return false;
    }

    private boolean tryField(final String key, final int value, final int index, final int next) {
        final Integer previous = fields.put(key, value);
        if (parseFrom(index + 1, next)) {
            return true;
        }
        if (previous == null) {
            fields.remove(key);
        } else {
            fields.put(key, previous);
        }
        return false;
    }

    /**
     * Whether the numeric element at {@code index}, reading {@code key}, skips the input's whitespace before it.
     * Every element but the four-digit year does, which {@link #parseFourDigitYear} reads itself. Of the elements
     * another element of the same field follows, only a day does ('2020 123' is January 3rd under YYYYDDD).
     */
    private boolean skipsBlanksBefore(final String key, final int index) {
        if (!DAY.equals(key) && sameFieldFollows(key, index)) {
            return false;
        }
        return !YEAR.equals(key) || !"YYYY".equals(pieces.get(index).element());
    }

    /**
     * The YYYY element. Input spaces before it - spaces only, not tabs or line breaks, and not in an input whose
     * own trailing whitespace was taken off - are skipped after a separator of the model or after an element other
     * than a year, a MO of two digits, or a month or day that itself skipped whitespace and read two digits ('15 2020' is
     * 2020-01-15 under DDYYYY, '10 2020' 10:00 under HH24YYYY, where '01 15 2020' under MMDDYYYY and '15\t2020'
     * under DDYYYY are refused). With a separator or the end after it, the year is then read as anywhere else.
     * With an element after it, the year is the three digits after a single space - the space counts in its four
     * places - and the element after it reads as many digits as it needs, fewest first ('01 202001' is 0202-01-01
     * under MMYYYYDD, '15 202012' 0202-12-15 under DDYYYYMM).
     */
    private boolean parseFourDigitYear(final int index, final int at) {
        final boolean followed = elementFollows(index);
        final int[] widths = followed ? ADJACENT_YEAR_WIDTHS : YEAR_WIDTHS;
        if (followed && index > 0 && pieces.get(index - 1).isElement() && digitRun(at) == 2
                && at + 2 < input.length() && input.charAt(at + 2) == ' ') {
            // A year of two digits ends at the space after them: '0120 20' under MMYYYYDD is 0020-01-20.
            return tryField(YEAR, Integer.parseInt(input.substring(at, at + 2)), index, at + 2);
        }
        if (at >= input.length() || input.charAt(at) != ' ' || !yearSkipsSpaces(index, followed, at)) {
            return parseNumber(YEAR, widths, 0, 999_999_999, index, at);
        }
        int pos = at;
        while (pos < input.length() && input.charAt(pos) == ' ') {
            pos++;
        }
        if (skipBlanks(pos) > pos) {
            return false;
        }
        if (!followed) {
            return parseNumber(YEAR, widths, 0, 999_999_999, index, pos);
        }
        final int digits = Math.min(digitRun(pos), 3);
        // Two digits and the space after them fill the four places as well: '01 20 20' under MMYYYYDD is 0020-01-20.
        if (pos != at + 1 || digits < 2 || digits == 2 && (pos + 2 >= input.length() || input.charAt(pos + 2) != ' ')) {
            return false;
        }
        windowed[index] = true;
        final boolean read = tryField(YEAR, Integer.parseInt(input.substring(pos, pos + digits)), index, pos + 3);
        windowed[index] = false;
        return read;
    }

    private boolean yearSkipsSpaces(final int index, final boolean followed, final int at) {
        if (trimmed || index == 0) {
            return false;
        }
        final FormatPiece previous = pieces.get(index - 1);
        if (!previous.isElement()) {
            return true;
        }
        final String element = previous.element();
        return !widened[index - 1] && !YEAR.equals(numericField(element))
            // A MO that read one digit lets the year skip the space: '1 2020' reads under MOYYYY, '01 2020' does not.
            && (!"MO".equals(element) || !followed && (at < 2 || !Character.isDigit(input.charAt(at - 2))));
    }

    /**
     * Whether the element after {@code index} reads the same field: such an element reads its two digits first
     * even after whitespace, leaving the rest to the one after it ('2020 123' under YYYYDDD is January 3rd).
     */
    private boolean sameFieldFollows(final String key, final int index) {
        return index + 1 < pieces.size() && pieces.get(index + 1).isElement()
            && key.equals(numericField(pieces.get(index + 1).element()));
    }

    /** The field a numeric element reads, or null for any other element. */
    private static String numericField(final String element) {
        switch (element) {
            case "YYYY":
            case "YY":
            case "Y":
                return YEAR;
            case "MM":
            case "MO":
                return MONTH;
            case "DD":
            case "D":
                return DAY;
            case "HH24":
            case "H24":
            case "HH":
            case "H":
                return HOUR;
            case "HH12":
            case "H12":
                return HOUR12;
            case "MI":
            case "ME":
                return MINUTE;
            case "SS":
            case "S":
                return SECOND;
            default:
                return null;
        }
    }

    /**
     * The position after the input's whitespace from {@code pos} on: space, tab, line feed, vertical tab,
     * form feed and carriage return; a no-break space is not whitespace here.
     */
    private int skipBlanks(final int pos) {
        int at = pos;
        while (at < input.length() && isBlank(input.charAt(at))) {
            at++;
        }
        return at;
    }

    private static boolean isBlank(final char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
    }

    private int digitRun(final int pos) {
        int at = pos;
        while (at < input.length() && input.charAt(at) >= '0' && input.charAt(at) <= '9') {
            at++;
        }
        return at - pos;
    }

    /** The day read; without one, the first of the month, or its first weekday of the name read. */
    private int dayOf(final int year, final int month) {
        final Integer day = fields.get(DAY);
        final Integer weekday = fields.get(WEEKDAY);
        if (day != null || weekday == null) {
            return day != null ? day.intValue() : 1;
        }
        return LocalDate.of(year, month, 1).with(TemporalAdjusters.nextOrSame(DayOfWeek.of(weekday.intValue())))
            .getDayOfMonth();
    }

    /** Resolves the fields read so far, refusing a value no calendar day or clock can hold. */
    private boolean assemble() {
        final int year = fields.getOrDefault(YEAR, 1970);
        final int month = fields.getOrDefault(MONTH, 1);
        final boolean twelveHour = !fields.containsKey(HOUR) && fields.containsKey(HOUR12);
        int hour = twelveHour ? fields.get(HOUR12) : fields.getOrDefault(HOUR, 0);
        final Integer meridiem = fields.get(MERIDIEM);
        if (meridiem != null && meridiem == 1 && hour < 12) {
            hour += 12;
        } else if (meridiem != null && meridiem == 0 && hour == 12 && twelveHour) {
            hour = 0;
        }
        try {
            final LocalDateTime wall = LocalDateTime.of(LocalDate.of(year, month, dayOf(year, month)),
                LocalTime.of(hour, fields.getOrDefault(MINUTE, 0), fields.getOrDefault(SECOND, 0),
                    fields.getOrDefault(NANO, 0)));
            final Integer offset = fields.get(OFFSET);
            if (offset != null && Math.abs(offset) > ZoneOffset.MAX.getTotalSeconds()) {
                // Any two-digit hours are an offset (live-verified: TZH:TZM reads +99:59), kept as written.
                result = WideOffsetZone.at(wall, offset / 60);
            } else if (offset != null) {
                result = wall.atOffset(ZoneOffset.ofTotalSeconds(offset));
            } else if (zone != null) {
                result = wall.atOffset(
                    ZoneId.of(zone).getRules().getStandardOffset(wall.toInstant(ZoneOffset.UTC)));
            } else {
                result = wall;
            }
            return true;
        } catch (final DateTimeException invalid) {
            return false;
        }
    }
}
