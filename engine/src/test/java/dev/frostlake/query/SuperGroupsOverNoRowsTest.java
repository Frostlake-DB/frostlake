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

/** A GROUP BY of supergroups over no rows answers no row, the grand total's included. */
public class SuperGroupsOverNoRowsTest extends MeasuredCellsTestSupport {

    @Test
    public void noRowIsMade() {
        assertCells(new String[][] {
            {"SELECT a, COUNT(*) FROM (SELECT 1 AS a WHERE FALSE) GROUP BY ROLLUP (a)",
                ""},
            {"SELECT a, COUNT(*) FROM (SELECT 1 AS a WHERE FALSE) GROUP BY CUBE (a)",
                ""},
            {"SELECT a, COUNT(*) FROM (SELECT 1 AS a WHERE FALSE) GROUP BY GROUPING SETS ((a), ())",
                ""},
            {"SELECT COUNT(*) FROM (SELECT 1 AS a WHERE FALSE) GROUP BY GROUPING SETS (())",
                "",
                ENGINE_ONLY},
            {"SELECT COUNT(*) FROM (SELECT 1 AS a WHERE FALSE) GROUP BY ALL",
                "0"}
        });
    }
}
