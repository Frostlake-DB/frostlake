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
 * BINARY_AS_STRING(binary): the bytes read as the UTF-8 text they spell, whatever the format that wrote them, the
 * inverse of STRING_AS_BINARY. A NULL answers NULL, and the function takes its one argument.
 */
public class BinaryAsStringTest extends BaseDatabaseTest {
    @Test
    public void theBytesReadAsTheirText() {
        assertEquals("[abc, hi, hi]", StatementAnswers.firstRowOf(engine,
            "SELECT BINARY_AS_STRING(TO_BINARY('616263', 'HEX')), BINARY_AS_STRING(TO_BINARY('aGk=', 'BASE64')), "
                + "BINARY_AS_STRING(STRING_AS_BINARY('hi'))").toString());
        assertEquals("[true, 0]", StatementAnswers.firstRowOf(engine,
            "SELECT BINARY_AS_STRING(TO_BINARY('C3A9', 'HEX')) = '\u00e9', LENGTH(BINARY_AS_STRING(TO_BINARY('', 'HEX')))")
            .toString(), "two bytes of one character are one character, and no bytes are the empty text");
    }

    @Test
    public void aNullAnswersNull() {
        assertEquals("[null]", StatementAnswers.firstRowOf(engine, "SELECT BINARY_AS_STRING(NULL::BINARY)").toString());
        engine.execute("CREATE TABLE bs (id INT, b BINARY)");
        engine.execute("INSERT INTO bs SELECT 1, TO_BINARY('61', 'HEX') UNION ALL SELECT 2, NULL");
        assertEquals("[a]", StatementAnswers.firstRowOf(engine, "SELECT BINARY_AS_STRING(b) FROM bs WHERE id = 1").toString());
        assertEquals("[null]", StatementAnswers.firstRowOf(engine, "SELECT BINARY_AS_STRING(b) FROM bs WHERE id = 2").toString());
    }

    @Test
    public void theBinaryIsItsOneArgument() {
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "not enough arguments for function [BINARY_AS_STRING()], expected 1, got 0",
            StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING()"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "too many arguments for function [BINARY_AS_STRING(TO_BINARY('61', 'HEX'), 1)] expected 1, got 2",
            StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING(TO_BINARY('61', 'HEX'), 1)"));
    }

    /** Only a BINARY is read: a text, a number, a BOOLEAN and a date are refused by the call's types. */
    @Test
    public void anArgumentThatIsNoBinaryIsRefusedByItsType() {
        final String refused = "SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'BINARY_AS_STRING': (";
        assertEquals(refused + "VARCHAR(1))", StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING('a')"));
        assertEquals(refused + "NUMBER(1,0))", StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING(1)"));
        assertEquals(refused + "BOOLEAN)", StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING(TRUE)"));
        assertEquals(refused + "DATE)", StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING('2024-01-01'::DATE)"));
        assertEquals(refused + "VARIANT)", StatementAnswers.refusalOf(engine,
            "SELECT BINARY_AS_STRING(TO_VARIANT('ab'))"), "a VARIANT is not looked into for a BINARY");
        engine.execute("CREATE TABLE bs_text (t VARCHAR(5))");
        assertEquals(refused + "VARCHAR(5))", StatementAnswers.refusalOf(engine, "SELECT BINARY_AS_STRING(t) FROM bs_text"),
            "over no row too");
    }
}
