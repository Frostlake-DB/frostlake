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

package dev.frostlake.jdbc;

import dev.frostlake.BaseJdbcTest;
import dev.frostlake.LiveSnowflake;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the tests that assert statements and their answers with a refusal's code and SQLSTATE share: a statement's answer
 * is its rows, {@code done} where it answers none, or {@code code|state|sentence}, on one line.
 */
public abstract class CodedAnswersTestSupport extends BaseJdbcTest {

    /** A statement's answer on one line. */
    protected String answer(final String sql) {
        try {
            if (!statement.execute(sql)) {
                return "done";
            }
            final ResultSet rs = statement.getResultSet();
            final int columns = rs.getMetaData().getColumnCount();
            final StringBuilder out = new StringBuilder();
            while (rs.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int c = 1; c <= columns; c++) {
                    out.append(c == 1 ? "" : "|").append(rs.getString(c));
                }
            }
            return out.toString();
        } catch (final SQLException refused) {
            // The role a privilege hint names is the session's own.
            return refused.getErrorCode() + "|" + refused.getSQLState() + "|"
                + refused.getMessage().replace("\n", " | ").replaceAll(
                    "Your primary role \\S+ (or one of your secondary roles )?must", "Your primary role <ROLE> $1must");
        }
    }

    /** Asserts one statement reads as measured. */
    protected void assertAnswer(final String expected, final String sql) {
        assertEquals(expected, answer(sql), sql);
    }

    /**
     * Asserts one statement reads as the engine reads it today, where the account's own answer is not known to be the
     * same: the statement runs on the account too, its answer unread.
     */
    protected void assertEngineAnswer(final String expected, final String sql) {
        final String answered = answer(sql);
        if (!LiveSnowflake.enabled()) {
            assertEquals(expected, answered, sql);
        }
    }
}
