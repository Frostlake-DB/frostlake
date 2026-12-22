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
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a suite file must be before a case of it runs, and how each departure is told. */
public class SuiteFormatTest {

    private static final String STEPS = "\"steps\": [{\"sql\": \"SELECT 1\", \"expect\": {\"value\": \"1\"}}]";

    /** The faults of the suite "s", in s.json, whose list of tests is given. */
    private static List<String> faults(final String... tests) {
        return SuiteFormat.faults("s.json",
            Json.parse("{\"suite\": \"s\", \"tests\": [" + String.join(", ", tests) + "]}"));
    }

    /** The faults of a test "t" whose one step holds {@code expect}. */
    private static List<String> expectFaults(final String expect) {
        return faults("{\"name\": \"t\", \"steps\": [{\"sql\": \"SELECT 1\", \"expect\": " + expect + "}]}");
    }

    @Test
    public void aWellFormedSuiteHasNoFault() {
        assertEquals(List.of(), faults("{\"name\": \"t\", \"tags\": [\"x\"], \"skip\": {\"backends\": [\"http\", \"js\"],"
            + " \"reason\": \"why\"}, \"steps\": [{\"sql\": \"\"}, {\"sql\": \"SELECT 1\", \"expect\": {\"ordered\": true,"
            + " \"rows\": [[\"1\", null], [2, true]], \"rowCount\": 2, \"columns\": [\"A\", \"B\"], \"updateCount\": 0}}]}"));
    }

    @Test
    public void anUnknownKeyIsAFaultAtEveryLevel() {
        assertEquals(List.of("suite: unknown key \"skip\""),
            SuiteFormat.faults("s.json",
                Json.parse("{\"suite\": \"s\", \"skip\": {}, \"tests\": [{\"name\": \"t\", " + STEPS + "}]}")));
        assertEquals(List.of("test 1: unknown key \"tag\""), faults("{\"name\": \"t\", \"tag\": [], " + STEPS + "}"));
        assertEquals(List.of("t skip: unknown key \"why\""), faults("{\"name\": \"t\", \"skip\": {\"backends\":"
            + " [\"http\"], \"reason\": \"r\", \"why\": \"w\"}, " + STEPS + "}"));
        assertEquals(List.of("t step 1 expect: unknown key \"rowcount\""),
            expectFaults("{\"value\": \"1\", \"rowcount\": 1}"));
        assertEquals(List.of("t step 1 expect error: unknown key \"message\""),
            expectFaults("{\"error\": {\"message\": \"x\"}}"));
    }

    @Test
    public void aValueOfTheWrongTypeIsAFault() {
        assertEquals(List.of("t step 1 expect: \"rowCount\" must be a whole number, not negative"),
            expectFaults("{\"rowCount\": \"1\"}"));
        assertEquals(List.of("t step 1 expect: \"updateCount\" must be a whole number, not negative"),
            expectFaults("{\"updateCount\": 1.5}"));
        assertEquals(List.of("t step 1 expect: \"value\" must be a string, a number, a boolean or null"),
            expectFaults("{\"value\": [\"1\"]}"));
        assertEquals(List.of("t step 1 expect: \"rows\" must be a list of rows"), expectFaults("{\"rows\": \"1\"}"));
        assertEquals(List.of("t step 1 expect: row 1 must be a list of cells"), expectFaults("{\"rows\": [\"1\"]}"));
        assertEquals(List.of("t step 1 expect: \"ordered\" must be a boolean"),
            expectFaults("{\"rows\": [], \"ordered\": \"true\"}"));
        assertEquals(List.of("t step 1 expect: \"columns\" must be a list of strings, not empty"),
            expectFaults("{\"columns\": \"A\"}"));
        assertEquals(List.of("t step 1 expect error: must be an object"), expectFaults("{\"error\": \"x\"}"));
        assertEquals(List.of("t step 1 expect error: \"code\" must be a string that is not blank"),
            expectFaults("{\"error\": {\"code\": 1003}}"));
        assertEquals(List.of("t step 1 expect: must be an object", "t: no step has an \"expect\", which only a test tagged"
            + " \"runs-only\" may do"), expectFaults("null"));
    }

    @Test
    public void aCheckThatCannotHoldIsAFault() {
        assertEquals(List.of("t step 1 expect: row 2 has 1 cells, the rows before it 2"),
            expectFaults("{\"rows\": [[\"1\", \"2\"], [\"1\"]]}"));
        assertEquals(List.of("t step 1 expect: \"ordered\" says how \"rows\" compare, and there are none"),
            expectFaults("{\"value\": \"1\", \"ordered\": true}"));
        assertEquals(List.of("t step 1 expect: \"error\" stands alone, since a refused statement answers nothing else"),
            expectFaults("{\"error\": {\"messageContains\": \"x\"}, \"rowCount\": 0}"));
        assertEquals(List.of("t step 1 expect: holds no check"), expectFaults("{}"));
    }

    @Test
    public void namesAreTheFilesAndTheCasesOwn() {
        assertEquals(List.of("suite: \"suite\" is \"s\" in the file other.json"),
            SuiteFormat.faults("other.json",
                Json.parse("{\"suite\": \"s\", \"tests\": [{\"name\": \"t\", " + STEPS + "}]}")));
        assertEquals(List.of("t: another test of the suite has this name"),
            faults("{\"name\": \"t\", " + STEPS + "}", "{\"name\": \"t\", " + STEPS + "}"));
        assertEquals(List.of("t skip: unknown backend \"htpp\""), faults("{\"name\": \"t\", \"skip\": {\"backends\":"
            + " [\"htpp\"], \"reason\": \"r\"}, " + STEPS + "}"));
        assertEquals(List.of("suite: \"tests\" must be a list, not empty"), faults());
    }

    @Test
    public void aCaseThatChecksNothingSaysSo() {
        final String bare = "\"steps\": [{\"sql\": \"SELECT 1\"}]";
        assertEquals(List.of("t: no step has an \"expect\", which only a test tagged \"runs-only\" may do"),
            faults("{\"name\": \"t\", " + bare + "}"));
        assertEquals(List.of(), faults("{\"name\": \"t\", \"tags\": [\"runs-only\"], " + bare + "}"));
        assertEquals(List.of("t: is tagged \"runs-only\" for no reason"),
            faults("{\"name\": \"t\", \"tags\": [\"runs-only\"], " + STEPS + "}"));
    }

    @Test
    public void aCaseThatTakesAnyRefusalSaysSo() {
        final String any = "\"steps\": [{\"sql\": \"SELECT 1\", \"expect\": {\"error\": {}}}]";
        assertEquals(List.of("t: an empty \"error\" takes any failure, which only a test tagged \"any-refusal\" may do"),
            faults("{\"name\": \"t\", " + any + "}"));
        assertEquals(List.of(), faults("{\"name\": \"t\", \"tags\": [\"any-refusal\"], " + any + "}"));
        assertEquals(List.of("t: is tagged \"any-refusal\" for no reason"),
            faults("{\"name\": \"t\", \"tags\": [\"any-refusal\"], " + STEPS + "}"));
    }

    @Test
    public void aFaultySuiteIsRefusedWithEveryFault() {
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                SuiteFormat.require("s.json", Json.parse("{\"suite\": \"s\", \"tests\": [{\"nam\": \"t\", " + STEPS + "}]}"));
            }
        });
        assertEquals("s.json is not a valid suite:\n  test 1: unknown key \"nam\"\n  test 1: \"name\" must be a string that"
            + " is not blank", refused.getMessage());
    }

    @Test
    public void aKeyGivenTwiceIsRefused() {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                Json.parse("{\"value\": \"1\", \"value\": \"2\"}");
            }
        });
        assertEquals("JSON error at line 1, col 25: the key \"value\" is given twice", refused.getMessage());
    }
}
