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
 * Conversions out of a VARIANT that fail are refused in the VARIANT's words, and a DECODE of a number beside a VARIANT
 * reads its texts as JSON.
 */
public class VariantConversionRefusalsTest extends MeasuredCellsTestSupport {

    @Test
    public void medianOfAText() {
        engine.execute("CREATE OR REPLACE TABLE m (s VARCHAR)");
        engine.execute("INSERT INTO m VALUES ('9300000000')");
        assertCells(new String[][] {
            {"SELECT MEDIAN(s::VARIANT) FROM m", "REFUSED Failed to cast variant value \"9300000000\" to FIXED"},
        });
    }

    @Test
    public void decodeReadsTextsAsJson() {
        assertCells(new String[][] {
            {"SELECT DECODE(NULL::INT, 'x', 'a', PARSE_JSON('null'), 'jn', 'miss')",
                "REFUSED Error parsing JSON: unknown keyword \"x\", pos 2"},
            {"SELECT DECODE(1, '1', 'a', PARSE_JSON('null'), 'jn', 'miss')", "a", ENGINE_ONLY},
        });
    }

    @Test
    public void aBinaryPastItsWidth() {
        engine.execute("CREATE OR REPLACE PROCEDURE pb() RETURNS BINARY(2) LANGUAGE SQL AS $$ DECLARE v "
                     + "VARIANT DEFAULT TO_VARIANT(TO_BINARY('414243')); BEGIN RETURN v; END $$");
        engine.execute("CREATE OR REPLACE PROCEDURE pc() RETURNS BINARY LANGUAGE SQL AS $$ DECLARE v VARIANT "
                     + "DEFAULT TO_VARIANT(TO_BINARY('414243')); BEGIN RETURN v; END $$");
        assertCells(new String[][] {
            {"CALL pb()",
                "REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 73 : Failed "
                    + "to cast variant value \"414243\" to BINARY"},
            {"CALL pc()", "414243", ENGINE_ONLY},
        });
    }
}
