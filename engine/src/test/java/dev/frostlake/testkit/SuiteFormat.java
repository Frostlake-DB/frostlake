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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Holds a suite file to the format {@code testkit/SCHEMA.md} describes before any of its cases run. A misspelt key
 * or a value of the wrong JSON type would otherwise be read as no expectation at all, and its case would pass
 * whatever the statement answers.
 */
final class SuiteFormat {

    private static final Set<String> SUITE_KEYS = keys("suite", "description", "tags", "tests");
    private static final Set<String> TEST_KEYS = keys("name", "tags", "skip", "steps");
    private static final Set<String> SKIP_KEYS = keys("backends", "reason");
    private static final Set<String> STEP_KEYS = keys("sql", "expect");
    private static final Set<String> EXPECT_KEYS =
        keys("value", "rows", "ordered", "rowCount", "columns", "updateCount", "error");
    private static final Set<String> ERROR_KEYS = keys("messageContains", "code", "sqlState");
    /** The names a skip may give: this runner's backends, then the driver runners', which read the same files. */
    private static final Set<String> BACKENDS = keys("engine", "jdbc", "http", "sfjdbc", "snowflake",
        "ada", "dotnet", "engine-with-geo", "js", "php", "python", "ruby");
    /** Marks a test that claims no more than that its statements are accepted, so that none of its steps checks. */
    private static final String RUNS_ONLY = "runs-only";
    /** Marks a test holding a refusal whose sentence on the account is not known, so that any failure is taken. */
    private static final String ANY_REFUSAL = "any-refusal";

    private final List<String> faults = new ArrayList<>();

    private SuiteFormat() {
    }

    private static Set<String> keys(final String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    /**
     * Refuses a suite that is not spelled as the format has it, naming every fault and where it stands.
     *
     * @param fileName the suite's file name
     * @param document the parsed file
     * @return the suite
     */
    static Map<String, Object> require(final String fileName, final Object document) {
        final List<String> faults = faults(fileName, document);
        if (!faults.isEmpty()) {
            throw new IllegalArgumentException(fileName + " is not a valid suite:\n  " + String.join("\n  ", faults));
        }
        return Json.obj(document);
    }

    /**
     * Every departure of a suite from the format.
     *
     * @param fileName the suite's file name
     * @param document the parsed file
     * @return the faults in the file's order; none for a valid suite
     */
    static List<String> faults(final String fileName, final Object document) {
        final SuiteFormat format = new SuiteFormat();
        format.checkSuite(fileName, document);
        return format.faults;
    }

    private void checkSuite(final String fileName, final Object document) {
        final Map<String, Object> suite = object(document, "suite", SUITE_KEYS);
        if (suite == null) {
            return;
        }
        final String name = text(suite, "suite", "suite");
        if (name != null && !fileName.equals(name + ".json")) {
            faults.add("suite: \"suite\" is \"" + name + "\" in the file " + fileName);
        }
        if (suite.containsKey("description")) {
            text(suite, "description", "suite");
        }
        texts(suite, "tags", "suite", false);
        final List<Object> tests = filledList(suite, "tests", "suite");
        final Set<String> names = new HashSet<>();
        for (int i = 0; i < tests.size(); i++) {
            checkTest(tests.get(i), "test " + (i + 1), names);
        }
    }

    private void checkTest(final Object document, final String place, final Set<String> names) {
        final Map<String, Object> test = object(document, place, TEST_KEYS);
        if (test == null) {
            return;
        }
        final String name = text(test, "name", place);
        final String where = name == null ? place : name;
        if (name != null && !names.add(name)) {
            faults.add(where + ": another test of the suite has this name");
        }
        final List<String> tags = texts(test, "tags", where, false);
        if (test.containsKey("skip")) {
            checkSkip(test.get("skip"), where + " skip");
        }
        final List<Object> steps = filledList(test, "steps", where);
        boolean checksSomething = false;
        boolean takesAnyRefusal = false;
        for (int i = 0; i < steps.size(); i++) {
            final Map<String, Object> expect = checkStep(steps.get(i), where + " step " + (i + 1));
            checksSomething |= expect != null;
            final Map<String, Object> error = Json.getObj(expect, "error");
            takesAnyRefusal |= error != null && error.isEmpty();
        }
        requireTag(tags, RUNS_ONLY, !checksSomething, where, "no step has an \"expect\"");
        requireTag(tags, ANY_REFUSAL, takesAnyRefusal, where, "an empty \"error\" takes any failure");
    }

    private void checkSkip(final Object document, final String where) {
        final Map<String, Object> skip = object(document, where, SKIP_KEYS);
        if (skip == null) {
            return;
        }
        text(skip, "reason", where);
        for (final String backend : texts(skip, "backends", where, true)) {
            if (!BACKENDS.contains(backend)) {
                faults.add(where + ": unknown backend \"" + backend + "\"");
            }
        }
    }

    /** A test that checks less than its steps could says so with a tag, and no other test carries the tag. */
    private void requireTag(final List<String> tags, final String tag, final boolean needed, final String where,
                            final String why) {
        if (needed && !tags.contains(tag)) {
            faults.add(where + ": " + why + ", which only a test tagged \"" + tag + "\" may do");
        } else if (!needed && tags.contains(tag)) {
            faults.add(where + ": is tagged \"" + tag + "\" for no reason");
        }
    }

    /** Checks a step and hands back its expectation, null when it has none. */
    private Map<String, Object> checkStep(final Object document, final String where) {
        final Map<String, Object> step = object(document, where, STEP_KEYS);
        if (step == null) {
            return null;
        }
        // The empty statement is a statement a case may send.
        if (!(step.get("sql") instanceof String)) {
            faults.add(where + ": \"sql\" must be a string");
        }
        if (!step.containsKey("expect")) {
            return null;
        }
        final Map<String, Object> expect = object(step.get("expect"), where + " expect", EXPECT_KEYS);
        if (expect != null) {
            checkExpect(expect, where + " expect");
        }
        return expect;
    }

    private void checkExpect(final Map<String, Object> expect, final String where) {
        if (expect.isEmpty()) {
            faults.add(where + ": holds no check");
        }
        if (expect.containsKey("error")) {
            if (expect.size() > 1) {
                faults.add(where + ": \"error\" stands alone, since a refused statement answers nothing else");
            }
            checkError(expect.get("error"), where + " error");
        }
        if (expect.containsKey("value") && !scalar(expect.get("value"))) {
            faults.add(where + ": \"value\" must be a string, a number, a boolean or null");
        }
        if (expect.containsKey("rows")) {
            checkRows(expect.get("rows"), where);
        }
        if (expect.containsKey("ordered")) {
            if (!(expect.get("ordered") instanceof Boolean)) {
                faults.add(where + ": \"ordered\" must be a boolean");
            }
            if (!expect.containsKey("rows")) {
                faults.add(where + ": \"ordered\" says how \"rows\" compare, and there are none");
            }
        }
        count(expect, "rowCount", where);
        count(expect, "updateCount", where);
        texts(expect, "columns", where, expect.containsKey("columns"));
    }

    private void checkRows(final Object document, final String where) {
        final List<Object> rows = Json.arr(document);
        if (rows == null) {
            faults.add(where + ": \"rows\" must be a list of rows");
            return;
        }
        int width = -1;
        for (int i = 0; i < rows.size(); i++) {
            final List<Object> cells = Json.arr(rows.get(i));
            if (cells == null) {
                faults.add(where + ": row " + (i + 1) + " must be a list of cells");
                continue;
            }
            if (width >= 0 && cells.size() != width) {
                faults.add(where + ": row " + (i + 1) + " has " + cells.size() + " cells, the rows before it " + width);
            }
            width = cells.size();
            for (final Object cell : cells) {
                if (!scalar(cell)) {
                    faults.add(where + ": a cell of row " + (i + 1)
                        + " must be a string, a number, a boolean or null");
                }
            }
        }
    }

    private void checkError(final Object document, final String where) {
        final Map<String, Object> error = object(document, where, ERROR_KEYS);
        if (error == null) {
            return;
        }
        for (final String key : error.keySet()) {
            if (ERROR_KEYS.contains(key)) {
                text(error, key, where);
            }
        }
    }

    /** The object {@code document} is, its keys held to {@code known}; null, with a fault, when it is none. */
    private Map<String, Object> object(final Object document, final String where, final Set<String> known) {
        final Map<String, Object> object = Json.obj(document);
        if (object == null) {
            faults.add(where + ": must be an object");
            return null;
        }
        for (final String key : object.keySet()) {
            if (!known.contains(key)) {
                faults.add(where + ": unknown key \"" + key + "\"");
            }
        }
        return object;
    }

    private String text(final Map<String, Object> object, final String key, final String where) {
        final Object value = object.get(key);
        if (value instanceof String && !((String) value).isBlank()) {
            return (String) value;
        }
        faults.add(where + ": \"" + key + "\" must be a string that is not blank");
        return null;
    }

    private List<String> texts(final Map<String, Object> object, final String key, final String where,
                               final boolean required) {
        final List<String> texts = new ArrayList<>();
        if (!required && !object.containsKey(key)) {
            return texts;
        }
        final Collection<Object> items = Json.arr(object.get(key));
        if (items == null || required && items.isEmpty()) {
            faults.add(where + ": \"" + key + "\" must be a list of strings" + (required ? ", not empty" : ""));
            return texts;
        }
        for (final Object item : items) {
            if (item instanceof String) {
                texts.add((String) item);
            } else {
                faults.add(where + ": \"" + key + "\" holds " + item + ", which is no string");
            }
        }
        return texts;
    }

    private List<Object> filledList(final Map<String, Object> object, final String key, final String where) {
        final List<Object> items = Json.arr(object.get(key));
        if (items == null || items.isEmpty()) {
            faults.add(where + ": \"" + key + "\" must be a list, not empty");
            return new ArrayList<>();
        }
        return items;
    }

    private void count(final Map<String, Object> expect, final String key, final String where) {
        if (!expect.containsKey(key)) {
            return;
        }
        final Object value = expect.get(key);
        if (!(value instanceof BigDecimal) || ((BigDecimal) value).signum() < 0
                || ((BigDecimal) value).stripTrailingZeros().scale() > 0) {
            faults.add(where + ": \"" + key + "\" must be a whole number, not negative");
        }
    }

    private static boolean scalar(final Object value) {
        return value == null || value instanceof String || value instanceof BigDecimal || value instanceof Boolean;
    }
}
