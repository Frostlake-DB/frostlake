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

import dev.frostlake.AnyCorrelatedSubqueries;
import org.junit.jupiter.api.Test;

/** An EXISTS reading an aggregate over both its row and the outer one tests its value where every correlated subquery is answered. */
@AnyCorrelatedSubqueries
public class ExistsReadingMixedAggregateAnyTest extends MeasuredCellsTestSupport {

    @Test
    public void theValueDecidesTheRows() {
        engine.execute("CREATE TABLE fz (id INT)");
        engine.execute("INSERT INTO fz VALUES (1), (200)");
        engine.execute("CREATE TABLE g (s INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, 1), (2, 5)");
        assertCells(new String[][] {
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) AS m FROM g GROUP BY g.s HAVING m > "
                    + "100)",
                "200",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE NOT EXISTS (SELECT MAX(fz.id + g.v) AS m FROM g GROUP BY g.s HAVING m "
                    + "> 100)",
                "1",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) AS m, m + 1 AS k FROM g GROUP BY g.s "
                    + "HAVING k > 100)",
                "200",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) AS m FROM g GROUP BY g.s QUALIFY "
                    + "RANK() OVER (ORDER BY m) > 1) ORDER BY 1",
                "1 ;; 200",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) FROM g GROUP BY g.s INTERSECT SELECT "
                    + "201)",
                "200",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) FROM g GROUP BY g.s EXCEPT SELECT 1) "
                    + "ORDER BY 1",
                "1 ;; 200",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) FROM g GROUP BY g.s) ORDER BY 1",
                "1 ;; 200"},
            {"SELECT id, EXISTS (SELECT MAX(fz.id + g.v) AS m FROM g GROUP BY g.s HAVING m > 100) AS e FROM "
                    + "fz ORDER BY 1",
                "1|false ;; 200|true",
                ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) FROM g GROUP BY g.s HAVING MAX(fz.id + "
                    + "g.v) > 100)",
                "200",
                ENGINE_ONLY}
        });
    }
}
