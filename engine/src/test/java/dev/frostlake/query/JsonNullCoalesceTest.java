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
package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * COALESCE, NVL and IFNULL over a VARIANT's JSON null: they convert their arguments to the type they answer in
 * before looking for a NULL, so beside a text - where they answer a text - the JSON null is NULL and the next
 * argument is the answer, while beside a number or another VARIANT - where they answer a VARIANT - the JSON null
 * is a value and is the answer (live-verified). NVL2 takes the JSON null for a value and ZEROIFNULL for a NULL.
 */
public class JsonNullCoalesceTest extends MeasuredCellsTestSupport {

    @Test
    public void besideATextAJsonNullIsMissing() {
        assertCells(new String[][] {
            {"SELECT NVL(PARSE_JSON('{\"v\":null}'):v, 'x')::VARCHAR", "x"},
            {"SELECT IFNULL(PARSE_JSON('{\"v\":null}'):v, 'x')::VARCHAR", "x"},
            {"SELECT COALESCE(PARSE_JSON('{\"v\":null}'):v, 'x')::VARCHAR", "x"},
            {"SELECT COALESCE(PARSE_JSON('{\"v\":null}'):v, PARSE_JSON('{\"v\":null}'):v, 'y')::VARCHAR", "y"},
            {"SELECT COALESCE(PARSE_JSON('null'), 'z')", "z"},
            {"SELECT IFNULL(PARSE_JSON('{\"v\":\"null\"}'):v, 'x')::VARCHAR", "null"},
            {"SELECT NVL(PARSE_JSON('{\"v\":1}'):v, 'x'), NVL(PARSE_JSON('{\"v\":\"t\"}'):v, 'x'),"
                + " NVL(PARSE_JSON('{\"w\":1}'):v, 'x')", "1|t|x"},
            {"SELECT SYSTEM$TYPEOF(NVL(PARSE_JSON('{\"v\":null}'):v, 'x'))", "VARCHAR(134217728)[LOB]"},
        });
    }

    @Test
    public void besideANumberOrAVariantAJsonNullIsTheAnswer() {
        assertCells(new String[][] {
            {"SELECT IS_NULL_VALUE(NVL(PARSE_JSON('{\"v\":null}'):v, TO_VARIANT('x')))", "true"},
            {"SELECT IS_NULL_VALUE(NVL(PARSE_JSON('{\"v\":null}'):v, 5))", "true"},
            {"SELECT IS_NULL_VALUE(NVL(NULL, PARSE_JSON('{\"v\":null}'):v))", "true"},
            {"SELECT SYSTEM$TYPEOF(NVL(PARSE_JSON('{\"v\":null}'):v, 5))", "VARIANT[LOB]"},
            {"SELECT NVL('x', PARSE_JSON('{\"v\":null}'):v)", "x"},
        });
    }

    @Test
    public void nvl2AndZeroIfNullOverAJsonNull() {
        assertCells(new String[][] {
            {"SELECT NVL2(PARSE_JSON('{\"v\":null}'):v, 'set', 'unset')", "set"},
            {"SELECT ZEROIFNULL(PARSE_JSON('{\"v\":null}'):v) = 0", "true"},
            {"SELECT IFF(PARSE_JSON('{\"v\":null}'):v IS NULL, 'isnull', 'notnull')", "notnull"},
        });
    }
}
