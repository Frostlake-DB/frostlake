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

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A GEOGRAPHY line's centroid is computed on the sphere, as the account computes it: LINESTRING(0 0, 2 0) has
 * longitude 9.999999999999998e-01, not 1; a GEOMETRY line's stays planar. A refusal echoing ST_MAKEPOINT writes the
 * conversion of each argument to its DOUBLE parameter (live-verified).
 */
public class GeographyLineCentroidTest extends BaseDatabaseTest {

    private String cell(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
    }

    @Test
    public void aGeographyLinesCentroidIsSpherical() {
        assertEquals("{\"coordinates\":[9.999999999999998e-01,0.000000000000000e+00],\"type\":\"Point\"}",
            cell("SELECT ST_CENTROID(TO_GEOGRAPHY('LINESTRING(0 0, 2 0)'))"));
        assertEquals("POINT(1 1)", cell("SELECT ST_ASWKT(ST_CENTROID(TO_GEOMETRY('LINESTRING(0 0, 2 2)')))"));
    }

    @Test
    public void aMakePointRefusalEchoesItsConversions() {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("SELECT TO_VARCHAR(ST_MAKEPOINT(1, 2))");
            }
        });
        assertEquals("SQL compilation error:\ninvalid type [TO_VARCHAR(ST_MAKEPOINT(TO_DOUBLE(1), TO_DOUBLE(2)))] "
            + "for parameter 'TO_VARCHAR'", refused.getMessage());
    }
}
