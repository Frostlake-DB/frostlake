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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** What an expectation accepts of a backend's answer, and what it tells of one it does not. */
public class CompareTest {

    private static final EnumSet<Capability> ALL = EnumSet.allOf(Capability.class);
    private static final EnumSet<Capability> ROUNDING = EnumSet.complementOf(EnumSet.of(Capability.FLOAT_DIGITS));

    /** An answer of columns named C1, C2, ... of the given kind. */
    private static ExecResult answer(final CellKind kind, final String[]... rows) {
        final List<List<String>> grid = new ArrayList<>();
        for (final String[] row : rows) {
            grid.add(Arrays.asList(row));
        }
        final List<String> names = new ArrayList<>();
        final List<CellKind> kinds = new ArrayList<>();
        for (int i = 0; rows.length > 0 && i < rows[0].length; i++) {
            names.add("C" + (i + 1));
            kinds.add(kind);
        }
        final ExecResult result = new ExecResult();
        result.setColumns(names);
        result.setKinds(kinds);
        result.setRows(grid);
        return result;
    }

    private static String[] row(final String... cells) {
        return cells;
    }

    private static ExecResult refusal(final String message, final String code, final String state) {
        final ExecResult result = new ExecResult();
        result.setErrorMessage(message);
        result.setErrorCode(code);
        result.setSqlState(state);
        return result;
    }

    private static Outcome outcome(final String expect, final ExecResult result, final EnumSet<Capability> capabilities) {
        final Map<String, Object> block = Json.obj(Json.parse(expect));
        return Compare.check(block, result, capabilities);
    }

    /** What the check says of the answer, null when it accepts it. */
    private static String fault(final String expect, final ExecResult result) {
        return outcome(expect, result, ALL).detail();
    }

    @Test
    public void aNumberKeepsItsScale() {
        assertNull(fault("{\"value\": \"14.0\"}", answer(CellKind.TEXT, row("14.0"))));
        assertEquals("value [14.0] != expected [14]",
            fault("{\"value\": \"14\"}", answer(CellKind.TEXT, row("14.0"))));
        assertEquals("value [14] != expected [14.0]",
            fault("{\"value\": 14.0}", answer(CellKind.TEXT, row("14"))));
        assertNull(fault("{\"value\": 14}", answer(CellKind.TEXT, row("14"))));
    }

    @Test
    public void aLongNumberComparesToItsLastDigit() {
        assertEquals("value [12345678901234567890] != expected [12345678901234567891]",
            fault("{\"value\": \"12345678901234567891\"}", answer(CellKind.TEXT, row("12345678901234567890"))));
    }

    @Test
    public void nullIsNeitherTheEmptyTextNorTheWord() {
        assertNull(fault("{\"value\": null}", answer(CellKind.TEXT, row((String) null))));
        assertEquals("value [] != expected NULL", fault("{\"value\": null}", answer(CellKind.TEXT, row(""))));
        assertEquals("value [NULL] != expected NULL", fault("{\"value\": null}", answer(CellKind.TEXT, row("NULL"))));
        assertEquals("value NULL != expected []",
            fault("{\"value\": \"\"}", answer(CellKind.TEXT, row((String) null))));
        assertEquals("value NULL != expected [NULL]",
            fault("{\"value\": \"NULL\"}", answer(CellKind.TEXT, row((String) null))));
    }

    @Test
    public void aTextKeepsItsSpacesAndItsCase() {
        assertEquals("value [ a] != expected [a]", fault("{\"value\": \"a\"}", answer(CellKind.TEXT, row(" a"))));
        assertEquals("value [TRUE] != expected [true]",
            fault("{\"value\": \"true\"}", answer(CellKind.TEXT, row("TRUE"))));
    }

    @Test
    public void aBooleanComparesWhateverItsCase() {
        assertNull(fault("{\"value\": \"true\"}", answer(CellKind.BOOLEAN, row("TRUE"))));
        assertNull(fault("{\"value\": true}", answer(CellKind.BOOLEAN, row("TRUE"))));
        assertEquals("value [FALSE] != expected [true]",
            fault("{\"value\": \"true\"}", answer(CellKind.BOOLEAN, row("FALSE"))));
    }

    @Test
    public void aFloatComparesAsANumberToTheDigitsSpelledAndAtLeastTen() {
        assertNull(fault("{\"value\": \"3\"}", answer(CellKind.FLOAT, row("3.0"))));
        assertNull(fault("{\"value\": \"0.3333333333\"}", answer(CellKind.FLOAT, row("0.3333333333333333"))));
        assertEquals("value [0.3333334333] != expected [0.3333333]",
            fault("{\"value\": \"0.3333333\"}", answer(CellKind.FLOAT, row("0.3333334333"))));
        assertEquals("value [0.3333333333333334] != expected [0.3333333333333333]",
            fault("{\"value\": \"0.3333333333333333\"}", answer(CellKind.FLOAT, row("0.3333333333333334"))));
        assertNull(fault("{\"value\": \"NaN\"}", answer(CellKind.FLOAT, row("NaN"))));
        assertEquals("value [0.0] != expected [NaN]", fault("{\"value\": \"NaN\"}", answer(CellKind.FLOAT, row("0.0"))));
    }

    @Test
    public void aFloatIsHeldToTenDigitsWhereTheTransportRounds() {
        final ExecResult rounded = answer(CellKind.FLOAT, row("0.3333333333"));
        assertNull(outcome("{\"value\": \"0.3333333333333333\"}", rounded, ROUNDING).detail());
        assertEquals("value [0.3333333333] != expected [0.3333333333333333]",
            outcome("{\"value\": \"0.3333333333333333\"}", rounded, ALL).detail());
        assertEquals("value [0.3333333333] != expected [0.333333334]",
            outcome("{\"value\": \"0.333333334\"}", rounded, ROUNDING).detail());
    }

    @Test
    public void aValueNeedsARowAndAGridAResultSet() {
        assertEquals("no row to read a value from, expected NULL",
            fault("{\"value\": null}", answer(CellKind.TEXT)));
        assertEquals("no row to read a value from, expected NULL", fault("{\"value\": null}", new ExecResult()));
        assertEquals("no result set, expected rows ()", fault("{\"rows\": []}", new ExecResult()));
        assertEquals("no result set, expected one of rowCount 0", fault("{\"rowCount\": 0}", new ExecResult()));
        assertNull(fault("{\"rows\": [], \"rowCount\": 0}", answer(CellKind.TEXT)));
    }

    @Test
    public void rowsCompareAsABagUnlessOrdered() {
        final ExecResult result = answer(CellKind.TEXT, row("1", "a"), row("2", null), row("1", "a"));
        assertNull(fault("{\"rows\": [[\"2\", null], [\"1\", \"a\"], [\"1\", \"a\"]]}", result));
        assertNull(fault("{\"ordered\": true, \"rows\": [[\"1\", \"a\"], [\"2\", null], [\"1\", \"a\"]]}", result));
        assertEquals("rows differ (in order): expected ([2]NULL, [1][a], [1][a]) got ([1][a], [2]NULL, [1][a])",
            fault("{\"ordered\": true, \"rows\": [[\"2\", null], [\"1\", \"a\"], [\"1\", \"a\"]]}", result));
        assertEquals("rows differ: expected ([2]NULL, [2]NULL, [1][a]) got ([1][a], [2]NULL, [1][a])",
            fault("{\"rows\": [[\"2\", null], [\"2\", null], [\"1\", \"a\"]]}", result));
        assertEquals("rowCount 3 != expected 2", fault("{\"rowCount\": 2}", result));
    }

    @Test
    public void columnsCompareByCountAndExactName() {
        final ExecResult result = answer(CellKind.TEXT, row("1", "2"));
        assertNull(fault("{\"columns\": [\"C1\", \"C2\"]}", result));
        assertEquals("column[1] [C2] != expected [c2]", fault("{\"columns\": [\"C1\", \"c2\"]}", result));
        assertEquals("column count 2 != expected 1 [C1, C2]", fault("{\"columns\": [\"C1\"]}", result));
    }

    @Test
    public void aRefusalIsHeldToItsWordsItsCodeAndItsState() {
        final ExecResult refused = refusal("Object 'T' does not exist", "2003", "42S02");
        assertNull(fault("{\"error\": {\"messageContains\": \"DOES NOT EXIST\", \"code\": \"002003\","
            + " \"sqlState\": \"42S02\"}}", refused));
        assertEquals("error message [Object 'T' does not exist] does not contain [syntax]",
            fault("{\"error\": {\"messageContains\": \"syntax\"}}", refused));
        assertEquals("error code [2003] != expected [001003]",
            fault("{\"error\": {\"code\": \"001003\"}}", refused));
        assertEquals("sqlState [42S02] != expected [42000]",
            fault("{\"error\": {\"sqlState\": \"42000\"}}", refused));
        assertEquals("unexpected error: Object 'T' does not exist", fault("{\"rowCount\": 0}", refused));
        assertEquals("expected an error, statement succeeded", fault("{\"error\": {}}", answer(CellKind.TEXT)));
    }
}
