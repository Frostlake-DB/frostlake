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

package dev.frostlake.procedural;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A JSON null handed to a procedure is no value of a scalar parameter: the body receives a SQL NULL for a VARCHAR, a
 * NUMBER, a FLOAT, a BOOLEAN and a DATE, as a cast of the JSON null to the type gives one, and a Java handler a
 * {@code null}. A VARIANT parameter keeps the JSON null, which is a value.
 */
public class JsonNullArgumentTest extends MeasuredCellsTestSupport {

    private void assertReceives(final String expected, final String type) {
        engine.execute("CREATE OR REPLACE PROCEDURE takes(x " + type + ") RETURNS VARCHAR LANGUAGE SQL AS $$ BEGIN "
            + "RETURN IFF(x IS NULL, 'a SQL NULL', 'a value'); END; $$");
        assertAnswer(expected, "CALL takes(PARSE_JSON('null'))");
        assertAnswer(expected, "CALL takes(PARSE_JSON('{\"a\": null}'):a)");
    }

    @Test
    public void aScalarParameterReceivesASqlNull() {
        assertReceives("a SQL NULL", "VARCHAR");
        assertReceives("a SQL NULL", "NUMBER");
        assertReceives("a SQL NULL", "FLOAT");
        assertReceives("a SQL NULL", "BOOLEAN");
        assertReceives("a SQL NULL", "DATE");
        assertReceives("a value", "VARIANT");
    }

    @Test
    public void aJavaHandlerReceivesANull() {
        engine.execute("CREATE OR REPLACE PROCEDURE takes(x VARCHAR) RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = "
            + "'11' PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$ import "
            + "com.snowflake.snowpark_java.*; class H { public static String run(Session s, String x) { return x == "
            + "null ? \"a null\" : \"a value\"; } } $$");
        assertAnswer("a null", "CALL takes(PARSE_JSON('null'))");
        engine.execute("CREATE OR REPLACE PROCEDURE takes(x NUMBER) RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = "
            + "'11' PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$ import "
            + "com.snowflake.snowpark_java.*; class H { public static String run(Session s, Long x) { return x == "
            + "null ? \"a null\" : \"a value\"; } } $$");
        assertAnswer("a null", "CALL takes(PARSE_JSON('null'))");
    }
}
