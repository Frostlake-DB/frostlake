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

package dev.frostlake.testkit;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Checks one step's {@code expect} block against a backend's {@link ExecResult}. A cell compares as text, exactly:
 * a NUMBER with its scale, a text with its spaces and its case, and NULL apart from both the empty string and the
 * word {@code null}. A column's name compares exactly too, its case being the account's. Two kinds of column have no
 * one spelling across the transports (see {@link CellKind}): a BOOLEAN compares whatever its case, and a FLOAT as a
 * number, to the digits the expectation spells but at least {@value #FLOAT_DIGITS} of them, and to no more than that
 * where the transport rounds.
 */
final class Compare {

    /** The digits a FLOAT is held to when its expectation spells fewer. */
    static final int FLOAT_DIGITS = 10;

    private Compare() {
    }

    static Outcome check(final Map<String, Object> expect, final ExecResult result,
                         final Set<Capability> capabilities) {
        final Map<String, Object> error = Json.getObj(expect, "error");
        if (error != null) {
            return checkRefusal(error, result, capabilities);
        }
        if (result.failed()) {
            return Outcome.failure("unexpected error: " + result.getErrorMessage());
        }
        final Outcome outcome = Outcome.success();
        if (expect == null) {
            return outcome;
        }
        final boolean everyDigit = capabilities.contains(Capability.FLOAT_DIGITS);
        final List<List<String>> got = result.getRows();
        if (expect.containsKey("value")) {
            final String value = asString(expect.get("value"));
            if (got == null || got.isEmpty() || got.get(0).isEmpty()) {
                return Outcome.failure("no row to read a value from, expected " + show(value));
            }
            final String actual = got.get(0).get(0);
            if (!sameCell(value, actual, result.getKind(0), everyDigit)) {
                return Outcome.failure("value " + show(actual) + " != expected " + show(value));
            }
        }
        final List<Object> rows = Json.getArr(expect, "rows");
        if (rows != null) {
            final String diff = gridDiff(expectedGrid(rows), result,
                Boolean.TRUE.equals(Json.getBool(expect, "ordered")), everyDigit);
            if (diff != null) {
                return Outcome.failure(diff);
            }
        }
        final Integer rowCount = Json.getInt(expect, "rowCount");
        if (rowCount != null) {
            if (got == null) {
                return Outcome.failure("no result set, expected one of rowCount " + rowCount);
            }
            if (got.size() != rowCount) {
                return Outcome.failure("rowCount " + got.size() + " != expected " + rowCount);
            }
        }
        final List<Object> columns = Json.getArr(expect, "columns");
        if (columns != null) {
            if (!capabilities.contains(Capability.COLUMN_NAMES)) {
                outcome.skipCheck("COLUMN_NAMES: cannot check column names");
            } else {
                final String mismatch = columnMismatch(columns, result.getColumns());
                if (mismatch != null) {
                    return Outcome.failure(mismatch);
                }
            }
        }
        final Integer updateCount = Json.getInt(expect, "updateCount");
        if (updateCount != null) {
            if (!capabilities.contains(Capability.UPDATE_COUNT)) {
                outcome.skipCheck("UPDATE_COUNT: cannot check update count (not reported by this transport)");
            } else if (result.getUpdateCount() != updateCount) {
                return Outcome.failure("updateCount " + result.getUpdateCount() + " != expected " + updateCount);
            }
        }
        return outcome;
    }

    /** The statement is EXPECTED to fail: check it did, and with the named message, code and state. */
    private static Outcome checkRefusal(final Map<String, Object> error, final ExecResult result,
                                        final Set<Capability> capabilities) {
        if (!result.failed()) {
            return Outcome.failure("expected an error, statement succeeded");
        }
        final String want = Json.getStr(error, "messageContains");
        if (want != null && !result.getErrorMessage().toLowerCase(Locale.ROOT)
                .contains(want.toLowerCase(Locale.ROOT))) {
            return Outcome.failure("error message [" + result.getErrorMessage() + "] does not contain [" + want + "]");
        }
        final Outcome outcome = Outcome.success();
        final String code = Json.getStr(error, "code");
        final String state = Json.getStr(error, "sqlState");
        if (code == null && state == null) {
            return outcome;
        }
        if (!capabilities.contains(Capability.ERROR_CODE)) {
            outcome.skipCheck("ERROR_CODE: cannot check error code/sqlState (backend reports message only)");
            return outcome;
        }
        if (code != null && !sameErrorCode(code, result.getErrorCode())) {
            return Outcome.failure("error code [" + result.getErrorCode() + "] != expected [" + code + "]");
        }
        if (state != null && !state.equals(result.getSqlState())) {
            return Outcome.failure("sqlState [" + result.getSqlState() + "] != expected [" + state + "]");
        }
        return outcome;
    }

    /**
     * Whether a reported error code is the expected one. A corpus spells a code as the SQL REST API does,
     * six zero-padded digits ({@code 001003}), while a JDBC driver reports the vendor code as an int
     * ({@code 1003}), so two all-digit codes compare by their value; anything else compares exactly.
     */
    static boolean sameErrorCode(final String expected, final String actual) {
        if (actual == null) {
            return false;
        }
        if (allDigits(expected) && allDigits(actual)) {
            return withoutLeadingZeros(expected).equals(withoutLeadingZeros(actual));
        }
        return expected.equals(actual);
    }

    private static boolean allDigits(final String text) {
        if (text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String withoutLeadingZeros(final String digits) {
        int start = 0;
        while (start < digits.length() - 1 && digits.charAt(start) == '0') {
            start++;
        }
        return digits.substring(start);
    }

    private static List<List<String>> expectedGrid(final List<Object> rows) {
        final List<List<String>> grid = new ArrayList<>();
        for (final Object row : rows) {
            final List<String> cells = new ArrayList<>();
            for (final Object cell : Json.arr(row)) {
                cells.add(asString(cell));
            }
            grid.add(cells);
        }
        return grid;
    }

    private static String columnMismatch(final List<Object> expected, final List<String> actual) {
        final List<String> got = actual == null ? new ArrayList<String>() : actual;
        if (got.size() != expected.size()) {
            return "column count " + got.size() + " != expected " + expected.size() + " " + got;
        }
        for (int i = 0; i < expected.size(); i++) {
            if (!asString(expected.get(i)).equals(got.get(i))) {
                return "column[" + i + "] [" + got.get(i) + "] != expected [" + expected.get(i) + "]";
            }
        }
        return null;
    }

    private static String gridDiff(final List<List<String>> want, final ExecResult result, final boolean ordered,
                                   final boolean everyDigit) {
        final List<List<String>> got = result.getRows();
        if (got == null) {
            return "no result set, expected rows " + show(want);
        }
        boolean same = want.size() == got.size();
        final List<List<String>> left = new ArrayList<>(got);
        for (int i = 0; same && i < want.size(); i++) {
            // An unordered row takes the first row left that it matches; an ordered one only the row at its place.
            int match = 0;
            while (match < left.size() && !sameRow(want.get(i), left.get(match), result, everyDigit)) {
                match = ordered ? left.size() : match + 1;
            }
            same = match < left.size();
            if (same) {
                left.remove(match);
            }
        }
        return same ? null : "rows differ" + (ordered ? " (in order)" : "") + ": expected " + show(want) + " got "
            + show(got);
    }

    private static boolean sameRow(final List<String> want, final List<String> got, final ExecResult result,
                                   final boolean everyDigit) {
        if (want.size() != got.size()) {
            return false;
        }
        for (int i = 0; i < want.size(); i++) {
            if (!sameCell(want.get(i), got.get(i), result.getKind(i), everyDigit)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a cell is the expected one.
     *
     * @param want the expected cell, null for SQL NULL
     * @param got the cell the transport handed over, null for SQL NULL
     * @param kind how the cell's column compares
     * @param everyDigit whether the transport carries every digit of a FLOAT
     * @return true when they agree
     */
    static boolean sameCell(final String want, final String got, final CellKind kind, final boolean everyDigit) {
        if (want == null || got == null) {
            return want == null && got == null;
        }
        if (want.equals(got)) {
            return true;
        }
        switch (kind) {
            case BOOLEAN:
                return want.equalsIgnoreCase(got);
            case FLOAT:
                return sameFloat(want, got, everyDigit);
            default:
                return false;
        }
    }

    private static boolean sameFloat(final String want, final String got, final boolean everyDigit) {
        final BigDecimal expected;
        final BigDecimal actual;
        try {
            expected = new BigDecimal(want);
            actual = new BigDecimal(got);
        } catch (final NumberFormatException notFinite) {
            // NaN, inf and -inf have one spelling, which the caller has compared.
            return false;
        }
        final int digits = everyDigit ? Math.max(FLOAT_DIGITS, expected.precision()) : FLOAT_DIGITS;
        final MathContext held = new MathContext(digits);
        return expected.round(held).compareTo(actual.round(held)) == 0;
    }

    private static String show(final String cell) {
        return cell == null ? "NULL" : "[" + cell + "]";
    }

    private static String show(final List<List<String>> grid) {
        final StringBuilder text = new StringBuilder("(");
        for (final List<String> row : grid) {
            text.append(text.length() == 1 ? "" : ", ");
            for (final String cell : row) {
                text.append(show(cell));
            }
        }
        return text.append(')').toString();
    }

    /** A value's text; a JSON number is the text it is spelled as, scale included. */
    private static String asString(final Object value) {
        return value == null ? null : value instanceof BigDecimal ? ((BigDecimal) value).toPlainString()
            : String.valueOf(value);
    }
}
