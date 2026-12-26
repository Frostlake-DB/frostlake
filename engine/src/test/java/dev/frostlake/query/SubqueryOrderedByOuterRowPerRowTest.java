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

/**
 * A value's subquery ordered by the row around it takes its row in that order, where every correlated shape is
 * computed for each outer row: a key that names the outer row beside the subquery's own column reads the two apart,
 * though both relations name the column alike.
 */
@AnyCorrelatedSubqueries
public class SubqueryOrderedByOuterRowPerRowTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE o (i INT)");
        engine.execute("INSERT INTO o VALUES (1), (2)");
        engine.execute("CREATE TABLE g (i INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, 7), (2, 9)");
    }

    @Test
    public void aValueIsTakenInTheOrderOfTheOuterRow() {
        assertCells(new String[][] {
            {"SELECT (SELECT g.v FROM g ORDER BY o.i LIMIT 1) FROM o",
                "7 ;; 7"},
            {"SELECT i, (SELECT g.v FROM g ORDER BY o.i, g.v DESC LIMIT 1) FROM o ORDER BY 1",
                "1|9 ;; 2|9", ENGINE_ONLY},
            {"SELECT i, (SELECT g.v FROM g ORDER BY g.v * (o.i - 1.5) LIMIT 1) FROM o ORDER BY 1",
                "1|9 ;; 2|7", ENGINE_ONLY},
            {"SELECT i, (SELECT g.v FROM g ORDER BY ABS(g.i - o.i) LIMIT 1) FROM o ORDER BY 1",
                "1|7 ;; 2|9", ENGINE_ONLY},
            {"SELECT i, EXISTS (SELECT 1 FROM g ORDER BY o.i LIMIT 1) FROM o ORDER BY 1",
                "1|true ;; 2|true", ENGINE_ONLY},
        });
    }
}
