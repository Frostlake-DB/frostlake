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
 * A GEOGRAPHY's GeoJSON keeps its numbers as written, but a DOUBLE coordinate - one ST_MAKEPOINT, ST_CENTROID or a WKB
 * made, or one a GeoJSON input spelled with an exponent - is shown in the fifteen-decimal form.
 */
public class GeographyDoubleDisplayTest extends MeasuredCellsTestSupport {

    private static final String ONE_TWO =
        "{\"coordinates\":[1.000000000000000e+00,2.000000000000000e+00],\"type\":\"Point\"}";

    @Test
    public void aDoubleCoordinateIsShownInTheFifteenDecimalForm() {
        engine.execute("CREATE OR REPLACE TABLE gd (g GEOGRAPHY)");
        engine.execute("INSERT INTO gd SELECT ST_MAKEPOINT(1, 2)");
        assertCells(new String[][] {
            {"SELECT ST_MAKEPOINT(1, 2)", ONE_TWO},
            {"SELECT ST_MAKEPOINT(1.5, 2.25)",
                "{\"coordinates\":[1.500000000000000e+00,2.250000000000000e+00],\"type\":\"Point\"}"},
            {"SELECT TO_GEOGRAPHY(TO_BINARY('0101000000000000000000F03F0000000000000040'))", ONE_TWO},
            {"SELECT TO_GEOGRAPHY('{\"type\":\"Point\",\"coordinates\":[1e0,2]}')",
                "{\"coordinates\":[1.000000000000000e+00,2],\"type\":\"Point\"}"},
            {"SELECT g FROM gd", ONE_TWO},
            {"SELECT ST_MAKEPOINT(1, 2) AS a, TO_GEOGRAPHY('POINT(1 2)') AS b",
                ONE_TWO + "|{\"coordinates\":[1,2],\"type\":\"Point\"}"},
        });
    }

    @Test
    public void writtenNumbersKeepTheirText() {
        assertCells(new String[][] {
            {"SELECT TO_GEOGRAPHY('POINT(1 2)')", "{\"coordinates\":[1,2],\"type\":\"Point\"}"},
            {"SELECT TO_GEOGRAPHY('POINT(1.5 2)')", "{\"coordinates\":[1.5,2],\"type\":\"Point\"}"},
            {"SELECT TO_GEOGRAPHY('{\"type\":\"Point\",\"coordinates\":[1.0,2.50]}')",
                "{\"coordinates\":[1,2.5],\"type\":\"Point\"}"},
            {"SELECT ST_ASWKT(ST_MAKEPOINT(1, 2))", "POINT(1 2)"},
            {"SELECT ST_ASGEOJSON(ST_MAKEPOINT(1, 2))::VARCHAR", ONE_TWO},
            {"SELECT ST_ASGEOJSON(TO_GEOGRAPHY('POINT(1.5 2)'))::VARCHAR", "{\"coordinates\":[1.5,2],\"type\":\"Point\"}"},
        });
    }
}
