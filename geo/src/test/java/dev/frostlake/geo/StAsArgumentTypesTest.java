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

package dev.frostlake.geo;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * The ST_AS output functions read only a GEOGRAPHY or a GEOMETRY: any other declared type, and a call of no argument,
 * is refused by the call's argument types as the statement compiles, while a bare NULL is taken.
 */
public class StAsArgumentTypesTest extends MeasuredCellsTestSupport {

    private static String refused(final String function, final String types) {
        return "REFUSED SQL compilation error: error line 1 at position 7 | Invalid argument types for function '"
            + function + "': (" + types + ")";
    }

    @Test
    public void aTextIsNoGeospatialValue() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKB('POINT(1 2)')", refused("ST_ASWKB", "VARCHAR(10)")},
            {"SELECT ST_ASEWKT('POINT(1 2)')", refused("ST_ASEWKT", "VARCHAR(10)")},
            {"SELECT ST_ASEWKB('POINT(1 2)')", refused("ST_ASEWKB", "VARCHAR(10)")},
            {"SELECT ST_ASWKT('POINT(1 2)')", refused("ST_ASWKT", "VARCHAR(10)")},
            {"SELECT ST_ASTEXT('POINT(1 2)')", refused("ST_ASTEXT", "VARCHAR(10)")},
            {"SELECT ST_ASBINARY('POINT(1 2)')", refused("ST_ASBINARY", "VARCHAR(10)")},
            {"SELECT ST_ASGEOJSON('POINT(1 2)')", refused("ST_ASGEOJSON", "VARCHAR(10)")},
            {"SELECT ST_ASWKT('POINT(1 2)'::VARCHAR(5))", refused("ST_ASWKT", "VARCHAR(5)")},
            {"SELECT ST_ASWKT(CAST('x' AS VARCHAR))", refused("ST_ASWKT", "VARCHAR(134217728)")},
        });
    }

    @Test
    public void otherTypesAreRefusedAlike() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKB(123)", refused("ST_ASWKB", "NUMBER(3,0)")},
            {"SELECT ST_ASEWKT(123)", refused("ST_ASEWKT", "NUMBER(3,0)")},
            {"SELECT ST_ASGEOJSON(123)", refused("ST_ASGEOJSON", "NUMBER(3,0)")},
            {"SELECT ST_ASTEXT(1.5)", refused("ST_ASTEXT", "NUMBER(2,1)")},
            {"SELECT ST_ASBINARY(TRUE)", refused("ST_ASBINARY", "BOOLEAN")},
            {"SELECT ST_ASWKT(1::NUMBER(10,2))", refused("ST_ASWKT", "NUMBER(10,2)")},
            {"SELECT ST_ASWKT(1::FLOAT)", refused("ST_ASWKT", "FLOAT")},
            {"SELECT ST_ASWKT(CURRENT_DATE)", refused("ST_ASWKT", "DATE")},
            {"SELECT ST_ASWKT([1])", refused("ST_ASWKT", "ARRAY")},
            {"SELECT ST_ASWKT(PARSE_JSON('{\"type\":\"Point\",\"coordinates\":[1,2]}'))", refused("ST_ASWKT", "VARIANT")},
            {"SELECT ST_ASWKT(TO_BINARY('0101000000000000000000F03F0000000000000040'))",
                refused("ST_ASWKT", "BINARY(67108864)")},
        });
    }

    @Test
    public void noArgumentIsRefusedByItsTypes() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKB()", refused("ST_ASWKB", "")},
            {"SELECT ST_ASEWKT()", refused("ST_ASEWKT", "")},
            {"SELECT ST_ASEWKB()", refused("ST_ASEWKB", "")},
            {"SELECT ST_ASWKT()", refused("ST_ASWKT", "")},
            {"SELECT ST_ASGEOJSON()", refused("ST_ASGEOJSON", "")},
            {"SELECT ST_ASTEXT()", refused("ST_ASTEXT", "")},
            {"SELECT ST_ASBINARY()", refused("ST_ASBINARY", "")},
        });
    }

    @Test
    public void aGeospatialValueOrANullIsTaken() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(NULL)", "null"},
            {"SELECT ST_ASWKB(NULL)", "null"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POINT(1 2)'))", "POINT(1 2)"},
            {"SELECT ST_ASEWKT(TO_GEOGRAPHY('POINT(1 2)'))", "SRID=4326;POINT(1 2)"},
            {"SELECT ST_ASWKB(TO_GEOMETRY('POINT(1 2)'))", "0101000000000000000000F03F0000000000000040"},
            {"SELECT ST_ASWKT(ST_MAKEPOINT(1, 2))", "POINT(1 2)"},
            {"SELECT ST_ASWKT(1, 2)",
                "REFUSED SQL compilation error: error line 1 at position 7 | too many arguments for function "
                    + "[ST_ASWKT(1, 2)] expected 1, got 2"},
        });
    }

    @Test
    public void aRelationTakesTwoValuesOfOneKind() {
        final String text = "'POINT(1 1)'";
        final String geography = "TO_GEOGRAPHY('POINT(1 1)')";
        final String geometry = "TO_GEOMETRY('POINT(1 1)')";
        for (final String name : new String[] {"ST_COVERS", "ST_COVEREDBY", "ST_CONTAINS", "ST_WITHIN",
            "ST_INTERSECTS", "ST_DISJOINT", "ST_DISTANCE"}) {
            assertCells(new String[][] {
                {"SELECT " + name + "(" + text + ", " + text + ")", refused(name, "VARCHAR(10), VARCHAR(10)")},
                {"SELECT " + name + "(" + geometry + ")", refused(name, "GEOMETRY")},
                {"SELECT " + name + "(" + geography + ", " + geometry + ")", refused(name, "GEOGRAPHY, GEOMETRY")},
                {"SELECT " + name + "(" + geography + ", NULL)", "null"},
            });
        }
        assertCells(new String[][] {
            {"SELECT ST_DWITHIN(" + geometry + ", " + geometry + ", 1)",
                refused("ST_DWITHIN", "GEOMETRY, GEOMETRY, NUMBER(1,0)")},
            {"SELECT ST_DWITHIN(" + geography + ", " + geography + ", 1)", "true"},
        });
    }
}
