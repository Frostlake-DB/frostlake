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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * The times a container is built from print their own scales under a bare FF, though they are one time of day.
 */
public class ContainerTimeScaleTest extends MeasuredCellsTestSupport {

    @Test
    public void eachMemberKeepsItsScale() {
        engine.execute("CREATE OR REPLACE TABLE tt (t1 TIME(1), t9 TIME(9))");
        engine.execute("INSERT INTO tt VALUES ('03:00:00', '03:00:00')");
        engine.execute("ALTER SESSION SET TIME_OUTPUT_FORMAT = 'HH24:MI:SS.FF'");
        assertCells(new String[][] {
            {"SELECT ARRAY_CONSTRUCT(t1, t9)[0]::VARCHAR FROM tt", "03:00:00.0"},
            {"SELECT ARRAY_CONSTRUCT(t1, t9)[1]::VARCHAR FROM tt", "03:00:00.000000000", ENGINE_ONLY},
            {"SELECT OBJECT_CONSTRUCT('a', t1, 'b', t9)::VARCHAR FROM tt",
                "{\"a\":\"03:00:00.0\",\"b\":\"03:00:00.000000000\"}", ENGINE_ONLY},
        });
        engine.execute("ALTER SESSION UNSET TIME_OUTPUT_FORMAT");
    }

    @Test
    public void eachMemberOfALiteralKeepsItsScale() {
        engine.execute("CREATE OR REPLACE TABLE tt (t1 TIME(1), t9 TIME(9))");
        engine.execute("INSERT INTO tt VALUES ('03:00:00', '03:00:00')");
        engine.execute("ALTER SESSION SET TIME_OUTPUT_FORMAT = 'HH24:MI:SS.FF'");
        assertCells(new String[][] {
            {"SELECT [t1, t9][0]::VARCHAR FROM tt", "03:00:00.0"},
            {"SELECT [t1, t9]::VARCHAR FROM tt", "[\"03:00:00.0\",\"03:00:00.000000000\"]", ENGINE_ONLY},
            {"SELECT {'a': t1, 'b': t9}::VARCHAR FROM tt",
                "{\"a\":\"03:00:00.0\",\"b\":\"03:00:00.000000000\"}", ENGINE_ONLY},
        });
        engine.execute("ALTER SESSION UNSET TIME_OUTPUT_FORMAT");
    }

    /** A text that reads as JSON stays the text it is, in a literal as in the constructor functions. */
    @Test
    public void aTextMemberIsNoJson() {
        engine.execute("CREATE OR REPLACE TABLE tx (c VARCHAR)");
        engine.execute("INSERT INTO tx VALUES ('[1,2]')");
        assertCells(new String[][] {
            {"SELECT TYPEOF([c][0]) FROM tx", "VARCHAR"},
            {"SELECT TYPEOF(ARRAY_CONSTRUCT(c)[0]) FROM tx", "VARCHAR"},
            {"SELECT TYPEOF({'a': c}:a) FROM tx", "VARCHAR"},
        });
    }

    @Test
    public void aTextThatReadsAsJsonStaysAText() {
        assertCells(new String[][] {
            {"SELECT [c]::VARCHAR, [c][0]::VARCHAR, TYPEOF([c][0]), {'a': c}::VARCHAR FROM "
                + "(SELECT '[1,2]' c)",
                "[\"[1,2]\"]|[1,2]|VARCHAR|{\"a\":\"[1,2]\"}"},
            {"SELECT [c]::VARCHAR, {'a': c}::VARCHAR FROM VALUES ('{\"x\":1}'), ('12'), ('true') t(c)",
                "[\"{\\\"x\\\":1}\"]|{\"a\":\"{\\\"x\\\":1}\"} ;; [\"12\"]|{\"a\":\"12\"} ;; [\"true\"]|{\"a\":\"true\"}"},
        });
    }

    @Test
    public void aStoredTimestampOfThreePlaces() {
        engine.execute("CREATE OR REPLACE TABLE ts3 (v VARIANT, a ARRAY)");
        engine.execute("INSERT INTO ts3 SELECT TO_VARIANT('2024-01-01 00:00:00.006'::TIMESTAMP_NTZ(3)), "
            + "['2024-01-01 00:00:00.006'::TIMESTAMP_NTZ(3)]");
        assertCells(new String[][] {
            {"SELECT v::VARCHAR, a::VARCHAR, a[0]::VARCHAR FROM ts3",
                "2024-01-01 00:00:00.006|[\"2024-01-01 00:00:00.006\"]|2024-01-01 00:00:00.006"},
        });
    }
}
