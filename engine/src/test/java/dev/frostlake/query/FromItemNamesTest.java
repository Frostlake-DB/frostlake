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
 * Names a FROM item answers to: a date part's word in VALUES is a column, an unpivoted relation keeps its source's
 * alias, and an unaliased derived table is named in the refusal of a column its groups do not hold.
 */
public class FromItemNamesTest extends MeasuredCellsTestSupport {

    @Test
    public void aDatePartWordInValues() {
        assertCells(new String[][] {
            {"SELECT * FROM VALUES (day)",
                "REFUSED SQL compilation error: error line 1 at position 22 | invalid identifier 'DAY'"},
            {"SELECT * FROM VALUES (DATE_PART(day, '2024-01-02'::DATE))", "2", ENGINE_ONLY},
        });
    }

    @Test
    public void anUnpivotedRelationKeepsItsAlias() {
        engine.execute("CREATE OR REPLACE TABLE u (c VARCHAR, a INT, b INT)");
        engine.execute("INSERT INTO u VALUES ('x', 1, 2)");
        assertCells(new String[][] {
            {"SELECT x.c, val FROM u x UNPIVOT (val FOR col IN (a, b))", "x|1 ;; x|2"},
            {"SELECT p.c, p.val FROM u x UNPIVOT (val FOR col IN (a, b)) p", "x|1 ;; x|2", ENGINE_ONLY},
        });
    }

    @Test
    public void distinctOverAGroupByOrdinal() {
        assertCells(new String[][] {
            {"SELECT DISTINCT y FROM (SELECT x, y FROM (SELECT 1 AS x, 1 AS y UNION ALL SELECT 1, 2) "
                + "GROUP BY 1)",
                "REFUSED SQL compilation error: error line 1 at position 34 | '\"values\".Y' in select "
                    + "clause is neither an aggregate nor in the group by clause."},
            {"SELECT DISTINCT x FROM (SELECT x, y FROM (SELECT 1 AS x, 1 AS y UNION ALL SELECT 1, 2) "
                + "GROUP BY ALL)",
                "1", ENGINE_ONLY},
        });
    }
}
