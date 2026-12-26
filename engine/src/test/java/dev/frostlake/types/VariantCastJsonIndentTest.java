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
package dev.frostlake.types;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A semi-structured value converted to text - ::VARCHAR, CAST, TO_VARCHAR, TO_JSON, a concatenation - is compact
 * whatever the session's JSON_INDENT, which lays out only how a result column of an array or an object is displayed
 * (live-verified at widths 0, 2 and 4).
 */
public class VariantCastJsonIndentTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void values() {
        engine.execute("CREATE OR REPLACE TABLE vt (v VARIANT, o OBJECT, a ARRAY)");
        engine.execute("INSERT INTO vt SELECT PARSE_JSON('{\"b\":[1,2],\"a\":null}'), OBJECT_CONSTRUCT('x', 1),"
            + " ARRAY_CONSTRUCT(1, 2)");
    }

    @Test
    public void theTextIsCompactAtEveryWidth() {
        for (final String width : new String[] {"0", "2", "4"}) {
            engine.execute("ALTER SESSION SET JSON_INDENT = " + width);
            assertCells(new String[][] {
                {"SELECT v::VARCHAR, o::VARCHAR, a::VARCHAR, TO_VARCHAR(v), v::STRING FROM vt",
                    "{\"a\":null,\"b\":[1,2]}|{\"x\":1}|[1,2]|{\"a\":null,\"b\":[1,2]}|{\"a\":null,\"b\":[1,2]}"},
                {"SELECT CAST(v AS VARCHAR), TO_JSON(v), v::VARCHAR || '' FROM vt",
                    "{\"a\":null,\"b\":[1,2]}|{\"a\":null,\"b\":[1,2]}|{\"a\":null,\"b\":[1,2]}"},
                {"SELECT LENGTH(v::VARCHAR) FROM vt", "20"},
            });
        }
    }

    @Test
    public void aFunctionReadsTheCompactTextAtEveryWidth() {
        for (final String width : new String[] {"0", "2", "4"}) {
            engine.execute("ALTER SESSION SET JSON_INDENT = " + width);
            assertCells(new String[][] {
                {"SELECT PARSE_JSON('{\"a\":1}') || 'x' AS a, CONCAT(PARSE_JSON('{\"a\":1}')) AS b, "
                    + "LPAD(PARSE_JSON('{\"a\":1}'), 20) AS c",
                    "{\"a\":1}x|{\"a\":1}|             {\"a\":1}"},
                {"SELECT LISTAGG(v) AS a FROM (SELECT PARSE_JSON('{\"a\":1}') AS v)",
                    "{\"a\":1}"},
                {"SELECT LENGTH(PARSE_JSON('{\"a\":1}'))",
                    "7", ENGINE_ONLY},
            });
        }
    }
}
