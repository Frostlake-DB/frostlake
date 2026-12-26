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
 * An uncorrelated row NOT IN converts every place where a text meets a number, in every row of the set, whatever
 * its other places hold; the positive IN stops at the first place that differs (live-verified).
 */
public class RowNotInConversionTest extends MeasuredCellsTestSupport {

    private static final String REFUSED_Y = "REFUSED Numeric value 'y' is not recognized";

    @Test
    public void rowNotInConvertsEveryPlace() {
        engine.execute("CREATE OR REPLACE TABLE rn2 (k INT, s VARCHAR, v INT)");
        engine.execute("INSERT INTO rn2 VALUES (1, NULL, 10), (2, 'y', 20)");
        engine.execute("CREATE OR REPLACE TABLE rn3 (k INT, s VARCHAR, v INT)");
        engine.execute("INSERT INTO rn3 VALUES (NULL, 'y', 10), (3, NULL, 20)");
        assertCells(new String[][] {
            {"SELECT 1 WHERE (5, 2) NOT IN (SELECT k, s FROM rn2)", REFUSED_Y},
            {"SELECT 1 WHERE (5, 2.5) NOT IN (SELECT k, s FROM rn2)", REFUSED_Y},
            {"SELECT 1 WHERE (5, 2::FLOAT) NOT IN (SELECT k, s FROM rn2)", REFUSED_Y},
            {"SELECT 1 WHERE (5, 2) NOT IN (SELECT k, s FROM rn3)", REFUSED_Y},
            {"SELECT 1 WHERE (5, 2) NOT IN (SELECT 1, s FROM rn2)", REFUSED_Y},
            {"SELECT 1 WHERE (5, 2, 7) NOT IN (SELECT k, s, v FROM rn2)", REFUSED_Y},
            {"SELECT k FROM rn2 WHERE (k, 2) NOT IN (SELECT k + 10, s FROM rn2)", REFUSED_Y},
            {"SELECT 1 WHERE (2, 2) NOT IN (SELECT k, s FROM rn2)", REFUSED_Y},
            {"SELECT 1 WHERE (5, 'q') NOT IN (SELECT k, s FROM rn2)", ""},
            {"SELECT 1 WHERE (5, TRUE) NOT IN (SELECT k, s FROM rn2)", ""},
            {"SELECT 1 WHERE (NULL, 2) NOT IN (SELECT k, s FROM rn2)", ""},
            {"SELECT 1 WHERE (5, 2) NOT IN (SELECT k, s FROM rn2 WHERE k = 1)", ""},
            {"SELECT 1 WHERE (5, 2) IN (SELECT k, s FROM rn2)", ""},
            {"SELECT 1 WHERE NOT ((5, 2) IN (SELECT k, s FROM rn2))", "1"},
            {"SELECT 1 WHERE (5, 2) = ANY (SELECT k, s FROM rn2)", ""},
            {"SELECT k FROM rn2 o WHERE (o.k + 4, 2) NOT IN (SELECT k, s FROM rn2 i WHERE i.v = o.v) ORDER BY k",
                "1 ;; 2"},
        });
    }
}
