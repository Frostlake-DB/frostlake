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
 * How DECODE matches a VARIANT's JSON null. Compared as a VARIANT — beside a NULL, a number, a BOOLEAN, an ARRAY or
 * another VARIANT — a JSON null is a value: it matches a JSON null and nothing else, a NULL search value included.
 * Beside a text or a date the comparison takes that type, which reads the JSON null as SQL NULL, so a NULL search value
 * matches it. Every answer is live-verified.
 */
public class DecodeJsonNullTest extends MeasuredCellsTestSupport {

    @Test
    public void aJsonNullIsNoNullAsAVariant() {
        assertAnswer("miss|other|miss|miss",
            "SELECT DECODE(PARSE_JSON('null'), NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('{\"v\":null}'):v, NULL, 'n', 'other'), "
                + "DECODE(PARSE_JSON('[null]')[0], NULL, 'hit', 'miss'), "
                + "DECODE(NULL, PARSE_JSON('null'), 'hit', 'miss')");
        assertAnswer("2|null|miss",
            "SELECT DECODE(PARSE_JSON('null'), NULL, 1, 2), DECODE(PARSE_JSON('null'), 1, 'one', NULL, 'hit'), "
                + "DECODE(PARSE_JSON('null'), NULL, PARSE_JSON('null'), 'miss')");
        assertAnswer("miss|miss|miss|miss|miss",
            "SELECT DECODE(PARSE_JSON('null'), 1, 'one', NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), 1.5, 'one', NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), TRUE, 'one', NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), [1], 'one', NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), PARSE_JSON('1'), 'one', NULL, 'hit', 'miss')");
    }

    @Test
    public void aJsonNullMatchesAJsonNull() {
        assertAnswer("hit|hit|jn",
            "SELECT DECODE(PARSE_JSON('null'), PARSE_JSON('null'), 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('{\"v\":null}'):v, PARSE_JSON('null'), 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), 1, 'a', PARSE_JSON('null'), 'jn', 'miss')");
    }

    @Test
    public void aTextOrDateComparisonReadsItAsNull() {
        assertAnswer("hit|hit|hit|hit|miss",
            "SELECT DECODE(PARSE_JSON('null'), 'x', 'a', NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), NULL, 'hit', 'x', 'a', 'miss'), "
                + "DECODE(PARSE_JSON('null'), '2024-01-01'::DATE, 'one', NULL, 'hit', 'miss'), "
                + "DECODE(PARSE_JSON('null'), 'x', 'a', NULL, 'hit'), "
                + "DECODE(PARSE_JSON('null'), 'null', 'hit', 'miss')");
        assertAnswer("jn|jn|miss",
            "SELECT DECODE(PARSE_JSON('null'), 'x', 'a', PARSE_JSON('null'), 'jn', 'miss'), "
                + "DECODE(NULL::VARCHAR, PARSE_JSON('null'), 'jn', NULL, 'n', 'miss'), "
                + "DECODE('x', PARSE_JSON('null'), 'jn', NULL, 'n', 'miss')");
    }

    @Test
    public void aSqlNullStillMatchesNull() {
        assertAnswer("hit|hit|hit",
            "SELECT DECODE(PARSE_JSON('null')::VARCHAR, NULL, 'hit', 'miss'), "
                + "DECODE(TO_VARIANT(NULL), NULL, 'hit', 'miss'), DECODE(NULL, NULL, 'hit', 'miss')");
    }
}
