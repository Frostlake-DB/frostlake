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
 * A constant column a derived table or a CTE computes and the query reads in no select item is never computed: a
 * DISTINCT list drops it, a test for NULL and a comparison with a number are decided from its digits, and an ORDER BY
 * key of it orders nothing, so a product past its own type refuses nothing there.
 */
public class FoldedDerivedPredicateTest extends MeasuredCellsTestSupport {

    @Test
    public void anUnreadConstantColumnIsNeverComputed() {
        assertAnswer("1",
            "SELECT y FROM (SELECT DISTINCT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y)");
        assertAnswer("",
            "SELECT y FROM (SELECT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y) WHERE x IS NULL");
        assertAnswer("1",
            "SELECT y FROM (SELECT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y) WHERE x > 0 ORDER BY x");
        assertEngineAnswer("1",
            "SELECT y FROM (SELECT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y) WHERE x > 0");
        assertEngineAnswer("",
            "WITH c AS (SELECT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y) SELECT y FROM c WHERE x < 5");
    }

    @Test
    public void aReadColumnIsComputed() {
        assertEngineAnswer("REFUSED Numeric value '10000000000000000000000000000000000' is not recognized",
            "SELECT x FROM (SELECT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y) WHERE x IS NULL");
        assertEngineAnswer("REFUSED Numeric value '10000000000000000000000000000000000' is not recognized",
            "WITH c AS (SELECT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, 1 AS y) SELECT y, x FROM c WHERE x "
                + "> 5");
    }

    @Test
    public void distinctRowsAreKept() {
        assertEngineAnswer("1 ;; 1",
            "SELECT y FROM (SELECT DISTINCT column1 AS x, 1 AS y FROM VALUES (1), (2))");
        assertEngineAnswer("1 ;; 2",
            "SELECT y FROM (SELECT DISTINCT 1e17::NUMBER(38,3) * 1e17::NUMBER(38,3) AS x, column1 AS y FROM "
                + "VALUES (1), (1), (2)) ORDER BY y");
        assertEngineAnswer("1",
            "SELECT y FROM (SELECT 2::NUMBER(38,3) * 1.5 AS x, 1 AS y) WHERE x = 3");
        assertEngineAnswer("",
            "SELECT y FROM (SELECT 2::INT - 5 AS x, 1 AS y) WHERE x > 3");
    }
}
