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
 * TRANSFORM, FILTER and REDUCE take an ARRAY, a VARIANT - one that holds no array being the one element of its own -
 * or a NULL; any other input, a MAP and an OBJECT included, is refused at the call, the lambda typed as the function
 * would bind it: the element a VARIANT, TRANSFORM's index a NUMBER(38,0), REDUCE's accumulator its initial value's
 * type with a number widened to 38 digits, a declared parameter its own type. Every answer is live-verified.
 */
public class HigherOrderInputTypeTest extends MeasuredCellsTestSupport {

    private static String refused(final String function, final String types) {
        return "REFUSED SQL compilation error: error line 1 at position 7 | Invalid argument types for function '"
            + function + "': (" + types + ")";
    }

    @Test
    public void aMapAnObjectOrAScalarIsRefused() {
        assertCells(new String[][] {
            {"SELECT TRANSFORM({'a':1}::MAP(VARCHAR, INT), x -> x)",
                refused("TRANSFORM", "MAP(VARCHAR(134217728), NUMBER(38,0)), FUNCTION(VARIANT)")},
            {"SELECT TRANSFORM({'a':1}::MAP(VARCHAR, INT), (k, v) -> v)",
                refused("TRANSFORM", "MAP(VARCHAR(134217728), NUMBER(38,0)), FUNCTION(VARIANT,NUMBER(38,0))")},
            {"SELECT TRANSFORM({'a':1}::MAP(VARCHAR, INT), (k VARCHAR, v INT) -> v)",
                refused("TRANSFORM",
                    "MAP(VARCHAR(134217728), NUMBER(38,0)), FUNCTION(VARCHAR(134217728),NUMBER(38,0))")},
            {"SELECT FILTER({'a':1}::MAP(VARCHAR, INT), x -> TRUE)",
                refused("FILTER", "MAP(VARCHAR(134217728), NUMBER(38,0)), FUNCTION(VARIANT)")},
            {"SELECT FILTER({'a':1}::MAP(VARCHAR, INT), (k, v) -> v > 0)",
                refused("FILTER", "MAP(VARCHAR(134217728), NUMBER(38,0)), FUNCTION(VARIANT,ANY)")},
            {"SELECT REDUCE({'a':1}::MAP(VARCHAR, INT), 0, (acc, x) -> acc)",
                refused("REDUCE",
                    "MAP(VARCHAR(134217728), NUMBER(38,0)), NUMBER(1,0), FUNCTION(NUMBER(38,0),VARIANT)")},
            {"SELECT TRANSFORM({'a':1}::OBJECT, x -> x)", refused("TRANSFORM", "OBJECT, FUNCTION(VARIANT)")},
            {"SELECT TRANSFORM({'a':1}::OBJECT, (x, i) -> x)",
                refused("TRANSFORM", "OBJECT, FUNCTION(VARIANT,NUMBER(38,0))")},
            {"SELECT REDUCE({'a':1}::OBJECT, 'x', (acc, x) -> acc)",
                refused("REDUCE", "OBJECT, VARCHAR(1), FUNCTION(VARCHAR(1),VARIANT)")},
            {"SELECT REDUCE({'a':1}::OBJECT, 1.5, (acc, x) -> acc)",
                refused("REDUCE", "OBJECT, NUMBER(2,1), FUNCTION(NUMBER(38,1),VARIANT)")},
            {"SELECT REDUCE({'a':1}::OBJECT, 1.5::FLOAT, (acc, x) -> acc)",
                refused("REDUCE", "OBJECT, FLOAT, FUNCTION(FLOAT,VARIANT)")},
            {"SELECT REDUCE({'a':1}::OBJECT, 0, (acc INT, x INT) -> acc)",
                refused("REDUCE", "OBJECT, NUMBER(1,0), FUNCTION(NUMBER(38,0),NUMBER(38,0))")},
            {"SELECT REDUCE('x', NULL, (acc, x) -> acc)",
                refused("REDUCE", "VARCHAR(1), VARIANT, FUNCTION(VARIANT,VARIANT)")},
            {"SELECT TRANSFORM('x', y -> y)", refused("TRANSFORM", "VARCHAR(1), FUNCTION(VARIANT)")},
            {"SELECT FILTER('x', y -> TRUE)", refused("FILTER", "VARCHAR(1), FUNCTION(VARIANT)")},
            {"SELECT TRANSFORM(1, y -> y)", refused("TRANSFORM", "NUMBER(1,0), FUNCTION(VARIANT)")},
            {"SELECT TRANSFORM(1, (x, i, j) -> x)", refused("TRANSFORM", "NUMBER(1,0), FUNCTION(VARIANT,ANY,ANY)")},
        });
    }

    @Test
    public void aVariantOrANullIsTaken() {
        assertCells(new String[][] {
            {"SELECT TRANSFORM(PARSE_JSON('[1,2]'), x -> x)::VARCHAR", "[1,2]"},
            {"SELECT TRANSFORM(PARSE_JSON('{\"a\":1}'), x -> x)::VARCHAR", "[{\"a\":1}]"},
            {"SELECT TRANSFORM(PARSE_JSON('5'), x -> x + 1)::VARCHAR", "[6.000000000000000e+00]"},
            {"SELECT FILTER(PARSE_JSON('5'), x -> x > 1)::VARCHAR", "[5]"},
            {"SELECT TRANSFORM(PARSE_JSON('\"s\"'), x -> x)::VARCHAR", "[\"s\"]"},
            {"SELECT TRANSFORM(PARSE_JSON('null'), x -> x)", "null"},
            {"SELECT TRANSFORM(NULL, x -> x)", "null"},
        });
    }
}
