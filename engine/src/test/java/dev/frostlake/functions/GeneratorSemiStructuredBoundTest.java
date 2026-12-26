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
 * A GENERATOR bound holding a VARIANT, an ARRAY or an OBJECT is no constant, however it is written, while a number
 * computed from one is; a NULL of one of those types is refused by its type instead.
 */
public class GeneratorSemiStructuredBoundTest extends MeasuredCellsTestSupport {

    private static final String NO_CONSTANT =
        "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, found ";

    @Test
    public void aSemiStructuredBoundIsNoConstant() {
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3::VARIANT))", NO_CONSTANT + "'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => CAST(3 AS VARIANT)))",
                NO_CONSTANT + "'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => TO_VARIANT(3)))", NO_CONSTANT + "'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3.5::VARIANT))",
                NO_CONSTANT + "'CAST(3.5 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 'x'::VARIANT))", NO_CONSTANT + "'CAST('x' AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => TRUE::VARIANT))",
                NO_CONSTANT + "'CAST(TRUE AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => PARSE_JSON('3')))", NO_CONSTANT + "'PARSE_JSON('3')'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => (SELECT PARSE_JSON('3'))))",
                NO_CONSTANT + "'PARSE_JSON('3')'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => [3]))", NO_CONSTANT + "'ARRAY_CONSTRUCT(3)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => ARRAY_CONSTRUCT()))", NO_CONSTANT + "'ARRAY_CONSTRUCT()'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => [1, 'x', NULL]))",
                NO_CONSTANT + "'ARRAY_CONSTRUCT(1, 'x', null)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => TO_ARRAY(3)))", NO_CONSTANT + "'CAST(3 AS ARRAY)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => {'a':3}))", NO_CONSTANT + "'OBJECT_CONSTRUCT('a', 3)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => OBJECT_CONSTRUCT()))",
                NO_CONSTANT + "'OBJECT_CONSTRUCT()'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => {'a':3, 'b':[1]}))",
                NO_CONSTANT + "'OBJECT_CONSTRUCT('a', 3, 'b', ARRAY_CONSTRUCT(1))'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => [3][0]))", NO_CONSTANT + "'GET(ARRAY_CONSTRUCT(3), 0)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => {'a':3}:a))",
                NO_CONSTANT + "'GET(OBJECT_CONSTRUCT('a', 3), 'a')'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(TIMELIMIT => 3::VARIANT))", NO_CONSTANT + "'CAST(3 AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(TIMELIMIT => '3'::VARIANT, ROWCOUNT => 2))",
                NO_CONSTANT + "'CAST('3' AS VARIANT)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3, TIMELIMIT => [1]))",
                "REFUSED SQL compilation error: | argument 2 to function GENERATOR needs to be constant, found "
                    + "'ARRAY_CONSTRUCT(1)'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3::VARIANT, TIMELIMIT => RANDOM()))",
                NO_CONSTANT + "'CAST(3 AS VARIANT)'"},
        });
    }

    @Test
    public void parseJsonIsNeverFolded() {
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => PARSE_JSON('3')::INT))",
                NO_CONSTANT + "'TO_NUMBER(PARSE_JSON('3'))'"},
        });
    }

    @Test
    public void aNumberComputedFromOneIsAConstant() {
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3::VARIANT::INT))", "3"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => TO_VARIANT(3)::INT))", "3"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => 3::VARIANT + 1))", "4"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => -3::VARIANT))",
                "REFUSED SQL compilation error: | Invalid value [-3] for function 'GENERATOR', parameter ROWCOUNT:  must "
                    + "be non-negative."},
        });
    }

    @Test
    public void aSemiStructuredNullIsRefusedByItsType() {
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => NULL::VARIANT))",
                "REFUSED SQL compilation error: | invalid type [VARIANT] for parameter 'ROWCOUNT'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => TO_VARIANT(NULL)))",
                "REFUSED SQL compilation error: | invalid type [VARIANT] for parameter 'ROWCOUNT'"},
            {"SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => NULL::ARRAY))",
                "REFUSED SQL compilation error: | invalid type [ARRAY] for parameter 'ROWCOUNT'"},
        });
    }
}
