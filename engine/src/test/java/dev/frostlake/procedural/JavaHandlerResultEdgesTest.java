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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A Java handler's value at the edges of what a {@code long} and the epoch count: a whole number of 2^63 or more, or
 * below -2^63, comes back as the number it is, a {@code java.sql.Timestamp} before 1970 with a fraction of a second
 * as the instant it counts, and a {@code java.sql.Time} that counts back from midnight is refused as no time of day.
 * The class states what follows from the handler's value and runs on the embedded engine alone.
 */
public class JavaHandlerResultEdgesTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE test_db");
        engine.execute("USE DATABASE test_db");
        engine.execute("USE SCHEMA public");
        engine.execute("ALTER SESSION SET TIMEZONE = 'UTC'");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** What a procedure of the given RETURNS answers whose handler hands back the Java expression. */
    private String returned(final String returns, final String javaType, final String expression) {
        engine.execute("CREATE OR REPLACE PROCEDURE edge() RETURNS " + returns
            + " LANGUAGE JAVA RUNTIME_VERSION = '11' PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$ "
            + "import com.snowflake.snowpark_java.*; class H { public static " + javaType + " run(Session s) { return "
            + expression + "; } } $$");
        try {
            engine.executeQuery("CALL edge()");
            return String.valueOf(engine.executeQuery(
                "SELECT $1::VARCHAR FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))").getRows().get(0).getValue(0));
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    @Test
    public void aWholeNumberPastALongComesBackAsItIs() {
        final String decimal = "java.math.BigDecimal";
        assertEquals("9223372036854775807",
            returned("NUMBER", decimal, "new java.math.BigDecimal(\"9223372036854775807\")"));
        assertEquals("9223372036854775808",
            returned("NUMBER", decimal, "new java.math.BigDecimal(\"9223372036854775808\")"));
        assertEquals("-9223372036854775808",
            returned("NUMBER", decimal, "new java.math.BigDecimal(\"-9223372036854775808\")"));
        assertEquals("-9223372036854775809",
            returned("NUMBER", decimal, "new java.math.BigDecimal(\"-9223372036854775809\")"));
        assertEquals("18446744073709551616",
            returned("NUMBER", decimal, "new java.math.BigDecimal(\"18446744073709551616\")"));
        // A text is read as a number the same way.
        assertEquals("9223372036854775808", returned("NUMBER", "String", "\"9223372036854775808\""));
        assertEquals("-9223372036854775809", returned("NUMBER", "String", "\"-9223372036854775809\""));
        assertEquals("9223372036854775809", returned("NUMBER", "String", "\"9223372036854775808.5\""));
    }

    @Test
    public void aTimestampBeforeTheEpochKeepsItsFraction() {
        final String timestamp = "java.sql.Timestamp";
        assertEquals("1969-12-31 23:59:58.500", returned("TIMESTAMP_NTZ", timestamp, "new java.sql.Timestamp(-1500L)"));
        assertEquals("1969-12-31 23:59:59.999", returned("TIMESTAMP_NTZ", timestamp, "new java.sql.Timestamp(-1L)"));
        assertEquals("1969-12-31 23:59:59.000", returned("TIMESTAMP_NTZ", timestamp, "new java.sql.Timestamp(-1000L)"));
        assertEquals("1969-12-31 23:59:58.500 Z",
            returned("TIMESTAMP_LTZ", timestamp, "new java.sql.Timestamp(-1500L)"));
        assertEquals("1969-12-31 23:59:58.500 Z",
            returned("TIMESTAMP_TZ", timestamp, "new java.sql.Timestamp(-1500L)"));
    }

    @Test
    public void aTimeBeforeMidnightIsNoTimeOfDay() {
        assertEquals("REFUSED Time value out of range: -1 ms in function EDGE with handler H.run",
            returned("TIME", "java.sql.Time", "new java.sql.Time(-1L)"));
        assertEquals("00:00:00", returned("TIME", "java.sql.Time", "new java.sql.Time(0L)"));
        assertEquals("23:59:59", returned("TIME", "java.sql.Time", "new java.sql.Time(86399999L)"));
        assertEquals("REFUSED Time value out of range: 86400000 ms in function EDGE with handler H.run",
            returned("TIME", "java.sql.Time", "new java.sql.Time(86400000L)"));
    }
}
