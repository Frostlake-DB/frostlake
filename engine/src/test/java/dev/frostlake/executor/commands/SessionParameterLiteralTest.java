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

package dev.frostlake.executor.commands;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link SessionParameterLiteral} reads a value given as text by the kind of the session parameter it is for, and has
 * no literal for a name that is no session parameter's or a value the parameter does not take.
 */
public class SessionParameterLiteralTest {

    @Test
    public void aBooleanReadsTrueAndFalseInAnyCase() {
        assertEquals("FALSE", SessionParameterLiteral.of("USE_CACHED_RESULT", "false"));
        assertEquals("FALSE", SessionParameterLiteral.of("use_cached_result", " FALSE "));
        assertEquals("TRUE", SessionParameterLiteral.of("USE_CACHED_RESULT", "True"));
        assertNull(SessionParameterLiteral.of("USE_CACHED_RESULT", "1"));
        assertNull(SessionParameterLiteral.of("USE_CACHED_RESULT", "yes"));
        assertNull(SessionParameterLiteral.of("USE_CACHED_RESULT", ""));
    }

    @Test
    public void aNumberReadsAWholeNumberInsideItsRange() {
        assertEquals("3", SessionParameterLiteral.of("WEEK_START", "3"));
        assertEquals("3", SessionParameterLiteral.of("WEEK_START", " 03 "));
        assertEquals("-1", SessionParameterLiteral.of("ROWS_PER_RESULTSET", "-1"));
        assertEquals("2147483647", SessionParameterLiteral.of("ROWS_PER_RESULTSET", "2147483647"));
        assertNull(SessionParameterLiteral.of("ROWS_PER_RESULTSET", "2147483648"));
        assertNull(SessionParameterLiteral.of("WEEK_START", "8"));
        assertNull(SessionParameterLiteral.of("WEEK_START", "3.0"));
        assertNull(SessionParameterLiteral.of("WEEK_START", "three"));
        assertNull(SessionParameterLiteral.of("WEEK_START", "true"));
    }

    @Test
    public void aTextTakesTheValueAsItIsWhereItsVocabularyHoldsIt() {
        assertEquals("'nightly load'", SessionParameterLiteral.of("QUERY_TAG", "nightly load"));
        assertEquals("'it''s a\\\\b'", SessionParameterLiteral.of("QUERY_TAG", "it's a\\b"));
        assertEquals("'42'", SessionParameterLiteral.of("QUERY_TAG", "42"));
        assertEquals("'true'", SessionParameterLiteral.of("QUERY_TAG", "true"));
        assertEquals("' padded '", SessionParameterLiteral.of("QUERY_TAG", " padded "));
        assertEquals("'json'", SessionParameterLiteral.of("JDBC_QUERY_RESULT_FORMAT", "json"));
        assertNull(SessionParameterLiteral.of("JDBC_QUERY_RESULT_FORMAT", "XML"));
        assertNull(SessionParameterLiteral.of("TIMEZONE", "Nowhere/Zone"));
        assertNull(SessionParameterLiteral.of("QUERY_TAG", "x".repeat(2001)));
        // A path's schemas are judged by the statement, in the session.
        assertEquals("'$current, no_such_schema'",
            SessionParameterLiteral.of("SEARCH_PATH", "$current, no_such_schema"));
    }

    @Test
    public void whatIsNoSessionParameterHasNoLiteral() {
        assertNull(SessionParameterLiteral.of("NO_SUCH_PARAMETER", "x"));
        // A parameter of the account alone, and one a session takes no value of.
        assertNull(SessionParameterLiteral.of("NETWORK_POLICY", "p"));
        assertNull(SessionParameterLiteral.of("AUTOCOMMIT_API_SUPPORTED", "true"));
        assertNull(SessionParameterLiteral.of("\"QUERY_TAG\"", "x"));
        assertNull(SessionParameterLiteral.of(null, "x"));
        assertNull(SessionParameterLiteral.of("QUERY_TAG", null));
    }
}
