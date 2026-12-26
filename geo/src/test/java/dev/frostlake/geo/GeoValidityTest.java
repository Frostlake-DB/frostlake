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
 * A polygon that is not valid is refused as it is read, unless the call takes invalid shapes: a GEOMETRY for a spike, a
 * ring that encloses no area and edges that cross or run along each other, a GEOGRAPHY for a ring whose edges cross.
 */
public class GeoValidityTest extends MeasuredCellsTestSupport {

    @Test
    public void geometries() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(TO_GEOMETRY('MULTIPOLYGON(((0 0,1 0,1 1,0 1,0 0)),((1 0,2 0,2 1,1 "
                + "1,1 0)))'))",
                "REFUSED Geometry validation failed: Geometry has invalid self-intersections. A "
                + "self-intersection point was found at (1, 1)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,1 1,1 0,0 1,0 0))'))",
                "REFUSED Geometry validation failed: Geometry has wrong orientation"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,0 4,0 0),(1 1,5 1,5 2,1 2,1 1))'))",
                "REFUSED Geometry validation failed: Geometry has invalid self-intersections. A "
                + "self-intersection point was found at (4, 1)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,4 6,4 4,0 4,0 0))'))",
                "REFUSED Geometry validation failed: Geometry has spikes. A spike point was found "
                + "with apex at (4, 6)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('MULTIPOLYGON(((0 0,1 0,1 1,0 1,0 0)),((1 1,2 1,2 2,1 "
                + "2,1 1)))'))",
                "MULTIPOLYGON(((0 0,1 0,1 1,0 1,0 0)),((1 1,2 1,2 2,1 2,1 1)))"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,1 1,1 0,0 1,0 0))', 0, TRUE))",
                "POLYGON((0 0,1 1,1 0,0 1,0 0))"},
        });
    }

    @Test
    public void geographies() {
        assertCells(new String[][] {
            {"SELECT TO_GEOGRAPHY('POLYGON((0 0,1 1,1 0,0 1,0 0))')",
                "REFUSED Geography validation failed: Edge (0.000000,0.000000) -- "
                + "(1.000000,1.000000) crosses edge (1.000000,0.000000) -- (0.000000,1.000000)"},
            {"SELECT ST_ASWKT(TO_GEOGRAPHY('POLYGON((0 0,1 1,1 0,0 1,0 0))', TRUE))",
                "POLYGON((0 0,1 1,1 0,0 1,0 0))"},
        });
    }

    @Test
    public void validShapesOfEitherWinding() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,0 4,4 4,4 0,0 0),(1 1,2 1,2 2,1 2,1 1))'))",
                "POLYGON((0 0,0 4,4 4,4 0,0 0),(1 1,2 1,2 2,1 2,1 1))", ENGINE_ONLY},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,0 4,0 0),(0 0,2 1,1 2,0 0))'))",
                "POLYGON((0 0,4 0,4 4,0 4,0 0),(0 0,2 1,1 2,0 0))", ENGINE_ONLY},
            {"SELECT TRY_TO_GEOMETRY('POLYGON((0 0,1 1,1 0,0 1,0 0))') IS NULL, "
                + "TRY_TO_GEOMETRY('POLYGON((0 0,1 1,1 0,0 1,0 0))', 0, TRUE) IS NULL",
                "true|false", ENGINE_ONLY},
        });
    }

    /** The rings are read clockwise, holes the other way, and the first edge that meets another one tells. */
    @Test
    public void edgesThatMeet() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,3 3,3 0,0 2,0 0))'))",
                "REFUSED Geometry validation failed: Geometry has invalid self-intersections. "
                + "A self-intersection point was found at (1.2, 1.2)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('MULTIPOLYGON(((0 0,2 0,2 2,0 2,0 0)),((1 1,3 1,3 "
                + "3,1 3,1 1)))'))",
                "REFUSED Geometry validation failed: Geometry has invalid self-intersections. "
                + "A self-intersection point was found at (1, 2)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,2 2,4 4,0 4,2 2,0 0))'))",
                "REFUSED Geometry validation failed: Geometry has invalid self-intersections. "
                + "A self-intersection point was found at (2, 2)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,0 4,0 0),(0 1,2 1,2 2,0 "
                + "1))'))",
                "POLYGON((0 0,4 0,4 4,0 4,0 0),(0 1,2 1,2 2,0 1))"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('LINESTRING(0 0,2 0,1 0)'))",
                "LINESTRING(0 0,2 0,1 0)"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,2 2,5 5,5 0,2 2,0 4,0 0))'))",
                "REFUSED Geometry validation failed: Geometry has invalid self-intersections. "
                + "A self-intersection point was found at (2, 2)", ENGINE_ONLY},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,0 4,0 2,1 3,1 1,0 2,0 0))'))",
                "POLYGON((0 0,4 0,4 4,0 4,0 2,1 3,1 1,0 2,0 0))", ENGINE_ONLY},
        });
    }

    @Test
    public void ringsInOneAnother() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,0 4,0 0),(5 5,6 5,6 6,5 6,5 "
                + "5))'))",
                "REFUSED Geometry validation failed: Geometry has interior rings defined "
                + "outside the outer boundary"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,9 0,9 9,0 9,0 0),(1 1,5 1,5 5,1 5,1 "
                + "1),(2 2,3 2,3 3,2 3,2 2))'))",
                "REFUSED Geometry validation failed: Geometry has nested interior rings"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('MULTIPOLYGON(((0 0,9 0,9 9,0 9,0 0)),((1 1,2 1,2 "
                + "2,1 2,1 1)))'))",
                "REFUSED Geometry validation failed: Multi-polygon has intersecting interiors"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('MULTIPOLYGON(((0 0,9 0,9 9,0 9,0 0),(1 1,5 1,5 "
                + "5,1 5,1 1)),((2 2,3 2,3 3,2 3,2 2)))'))",
                "MULTIPOLYGON(((0 0,9 0,9 9,0 9,0 0),(1 1,5 1,5 5,1 5,1 1)),((2 2,3 2,3 3,2 "
                + "3,2 2)))", ENGINE_ONLY},
            {"SELECT ST_ASWKT(TO_GEOMETRY('MULTIPOLYGON(((1 1,2 1,2 2,1 2,1 1)),((0 0,9 0,9 "
                + "9,0 9,0 0)))'))",
                "REFUSED Geometry validation failed: Multi-polygon has intersecting interiors", ENGINE_ONLY},
            {"SELECT ST_ASWKT(TO_GEOMETRY('POLYGON((0 0,4 0,4 4,0 4,0 0),(0 1,-2 1,-2 2,0 "
                + "1))'))",
                "REFUSED Geometry validation failed: Geometry has interior rings defined "
                + "outside the outer boundary", ENGINE_ONLY},
        });
    }

    /** Each member stands on its own. */
    @Test
    public void collections() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(TO_GEOMETRY('GEOMETRYCOLLECTION(POLYGON((0 0,1 1,1 0,0 1,0 "
                + "0)))'))",
                "REFUSED Geometry validation failed: Geometry has wrong orientation"},
            {"SELECT ST_ASWKT(TO_GEOMETRY('GEOMETRYCOLLECTION(POLYGON((0 0,2 0,2 2,0 2,0 "
                + "0)),POLYGON((1 1,3 1,3 3,1 3,1 1)))'))",
                "GEOMETRYCOLLECTION(POLYGON((0 0,2 0,2 2,0 2,0 0)),POLYGON((1 1,3 1,3 3,1 3,1 "
                + "1)))", ENGINE_ONLY},
        });
    }

    @Test
    public void geographyRings() {
        assertCells(new String[][] {
            {"SELECT ST_ASWKT(TO_GEOGRAPHY('POLYGON((0 0,4 0,4 4,4 6,4 4,0 4,0 0))'))",
                "POLYGON((0 0,4 0,4 4,4 6,4 4,0 4,0 0))"},
            {"SELECT ST_ASWKT(TO_GEOGRAPHY('POLYGON((0 0,4 0,4 4,0 4,0 0),(1 1,5 1,5 2,1 "
                + "2,1 1))'))",
                "REFUSED Geography validation failed: Loop 0 edge (4.000000,0.000000) -- "
                + "(4.000000,4.000000) crosses loop 1 edge (1.000000,1.000000) -- "
                + "(5.000000,1.000000)"},
            {"SELECT ST_ASWKT(TO_GEOGRAPHY('MULTIPOLYGON(((0 0,1 0,1 1,0 1,0 0)),((1 0,2 "
                + "0,2 1,1 1,1 0)))'))",
                "MULTIPOLYGON(((0 0,1 0,1 1,0 1,0 0)),((1 0,2 0,2 1,1 1,1 0)))"},
            {"SELECT ST_ASWKT(TO_GEOGRAPHY('POLYGON((0 0,4 0,4 4,0 4,0 0),(1 1,2 1,2 2,1 "
                + "2,1 1))'))",
                "POLYGON((0 0,4 0,4 4,0 4,0 0),(1 1,2 1,2 2,1 2,1 1))", ENGINE_ONLY},
        });
    }

    @Test
    public void tryForms() {
        assertCells(new String[][] {
            {"SELECT TRY_TO_GEOMETRY('POLYGON((0 0,1 1,1 0,0 1,0 0))') IS NULL, "
                + "TRY_TO_GEOGRAPHY('POLYGON((0 0,1 1,1 0,0 1,0 0))') IS NULL",
                "true|true"},
        });
    }
}
