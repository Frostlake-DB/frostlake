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

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TO_VARCHAR is a registered synonym of TO_CHAR (previously it resolved to "unknown function").
 * Format-string handling for both is a separate, still-pending item.
 */
public class ToVarcharTest extends BaseDatabaseTest {

    private String str(final String sql) {
        final Object v = engine.executeQuery(sql).getRows().get(0).getValue(0);
        return v == null ? null : v.toString();
    }

    @Test
    public void numberToString() {
        assertEquals("42", str("SELECT TO_VARCHAR(42)"));
    }

    @Test
    public void behavesLikeToChar() {
        assertEquals(str("SELECT TO_CHAR('hello')"), str("SELECT TO_VARCHAR('hello')"));
    }

    /** A call of the wrong number of arguments is counted with its echo, and a format is a text. */
    @Test
    public void argumentsAreCounted() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [TO_VARCHAR()], expected 1, got 0",
            StatementAnswers.refusalOf(engine, "SELECT TO_VARCHAR()"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [TO_VARCHAR(1, 2, 3)] expected 2, got 3",
            StatementAnswers.refusalOf(engine, "SELECT TO_VARCHAR(1, 2, 3)"));
        assertEquals(
            "SQL compilation error:\n"
                + "Format argument for function 'TO_VARCHAR' needs to be a string",
            StatementAnswers.refusalOf(engine, "SELECT TO_VARCHAR(1, 2)"));
    }

    /** A NULL value of any type answers NULL, as a NULL text for the format does. */
    @Test
    public void aNullValueOrFormatAnswersNull() {
        assertEquals(
            "[null, null, null, null, null, null]",
            StatementAnswers.firstRowOf(engine, "SELECT TO_VARCHAR(NULL), TO_VARCHAR(NULL::NUMBER), TO_VARCHAR(NULL::DATE, 'YYYY'), TO_VARCHAR(NULL::NUMBER, '99'), TO_VARCHAR(NULL::VARIANT), TO_VARCHAR(1, NULL::VARCHAR)").toString());
    }
}
