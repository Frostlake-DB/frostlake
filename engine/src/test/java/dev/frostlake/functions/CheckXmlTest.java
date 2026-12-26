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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * CHECK_XML: NULL for NULL / empty / valid XML, the parse-error message (no {@code Error parsing
 * XML:} prefix) for malformed XML, and the optional second argument accepted — as in Snowflake.
 */
public class CheckXmlTest extends BaseDatabaseTest {

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void validDocumentsAndNullishInputsReturnNull() {
        assertNull(scalar("SELECT CHECK_XML('<a>1</a>')"));
        assertNull(scalar("SELECT CHECK_XML(NULL)"));
        assertNull(scalar("SELECT CHECK_XML('')"));
        assertNull(scalar("SELECT CHECK_XML('<a attr=\"1\"><b/></a>', TRUE)"),
            "the optional disable_auto_convert argument is accepted");
    }

    @Test
    public void malformedXmlReturnsTheMessage() {
        final Object notXml = scalar("SELECT CHECK_XML('bad')");
        assertNotNull(notXml);
        assertFalse(notXml.toString().startsWith("Error parsing XML"),
            "CHECK_XML returns the bare message, without PARSE_XML's prefix");
        assertNotNull(scalar("SELECT CHECK_XML('<a><b></a>')"));
    }

    /** A call of the wrong number of arguments is counted with its echo. */
    @Test
    public void argumentsAreCounted() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "not enough arguments for function [CHECK_XML()], expected 1, got 0",
            StatementAnswers.refusalOf(engine, "SELECT CHECK_XML()"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [CHECK_XML('<a/>', TRUE, 3)] expected 2, got 3",
            StatementAnswers.refusalOf(engine, "SELECT CHECK_XML('<a/>', TRUE, 3)"));
    }

    /** The second argument is a flag: a text naming none is refused on the row, another type by the call's types. */
    @Test
    public void theSecondArgumentIsAFlag() {
        assertEquals("Boolean value 'x' is not recognized",
            StatementAnswers.refusalOf(engine, "SELECT CHECK_XML('<a/>', 'x')"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'CHECK_XML': (VARCHAR(4), ARRAY)",
            StatementAnswers.refusalOf(engine, "SELECT CHECK_XML('<a/>', [1])"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "Invalid argument types for function 'CHECK_XML': (VARCHAR(4), DATE)",
            StatementAnswers.refusalOf(engine, "SELECT CHECK_XML('<a/>', '2024-01-01'::DATE)"));
        assertEquals("[null, null, null, null, null]", StatementAnswers.firstRowOf(engine,
            "SELECT CHECK_XML('<a/>', 'true'), CHECK_XML('<a/>', 'FALSE'), CHECK_XML('<a/>', TRUE), "
                + "CHECK_XML('<a/>', 1), CHECK_XML('<a/>', NULL)").toString());
        assertEquals("[prematurely terminated XML document in a tag, pos 2]", StatementAnswers.firstRowOf(engine,
            "SELECT CHECK_XML('<a', TRUE)").toString(), "the flag changes nothing about validity");
    }
}
