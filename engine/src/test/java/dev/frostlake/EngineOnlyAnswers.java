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
package dev.frostlake;

import dev.frostlake.storage.ResultSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Assertions of what the engine answers today for a statement the account's own answer to which is not known to be
 * the same: the statement runs wherever the suite runs, and its answer is compared on the embedded engine alone. An
 * answered statement reads as its rows, cells joined by a bar and rows by {@code " ;; "}, and a refused one as
 * {@code REFUSED} and its message on one line.
 */
public final class EngineOnlyAnswers {

    private EngineOnlyAnswers() {
    }

    /**
     * A statement's answer.
     *
     * @param engine the engine the test runs against
     * @param sql    the statement
     * @return its rows, or its refusal on one line
     */
    public static String read(final DatabaseEngine engine, final String sql) {
        try {
            final ResultSet rs = engine.executeQuery(sql);
            final StringBuilder out = new StringBuilder();
            boolean firstRow = true;
            while (rs.next()) {
                if (!firstRow) {
                    out.append(" ;; ");
                }
                firstRow = false;
                for (int c = 0; c < rs.getColumnCount(); c++) {
                    out.append(c == 0 ? "" : "|").append(String.valueOf(rs.getValue(c)).replace("\n", " | "));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + String.valueOf(refused.getMessage()).replace("\n", " | ");
        }
    }

    /**
     * Asserts a statement reads as the engine reads it today; on the account the statement runs, its answer unread.
     *
     * @param engine   the engine the test runs against
     * @param expected the engine's answer
     * @param sql      the statement
     */
    public static void assertAnswer(final DatabaseEngine engine, final String expected, final String sql) {
        final String answered = read(engine, sql);
        if (!BaseDatabaseTest.isLiveSnowflake()) {
            assertEquals(expected, answered, sql);
        }
    }
}
