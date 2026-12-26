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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A condition inside an aggregate is settled by the statistics of the relation its names read where it stands: the
 * nearest FROM's, whatever a FROM nested in it or beside it calls by the same name, and with the NULLs an outer join
 * extends it by.
 */
public class PlanFactsScopeTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE TABLE g (k INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, -1), (2, 5), (3, 7)");
        engine.execute("CREATE TABLE h (k INT, v INT)");
        engine.execute("INSERT INTO h VALUES (1, 3), (2, 4)");
    }

    @Test
    public void anAliasReusedInANestedQueryIsAnotherRelation() {
        assertCells(new String[][] {
            {"SELECT (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM g x WHERE EXISTS (SELECT 1 FROM h x WHERE x.v > 0))", "2"},
            {"SELECT (SELECT SUM(IFF(g.v > 0, 1, 0)) FROM g WHERE EXISTS (SELECT 1 FROM h g WHERE g.v > 0))", "2"},
            {"SELECT (SELECT SUM(IFF(h.v > 0, 1, 0)) FROM g h WHERE EXISTS (SELECT 1 FROM h WHERE h.v > 0))", "2"},
            {"SELECT (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM g x JOIN (SELECT 1 FROM h x) y ON TRUE)", "4"},
            {"SELECT (SELECT SUM(IFF(x.v > 0, 1, 0) + (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM h x)) FROM g x)", "8"},
            {"SELECT k IN (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM g x WHERE EXISTS (SELECT 1 FROM h x WHERE x.v > 0))"
                + " FROM h ORDER BY k", "false ;; true"},
            {"SELECT x.k, (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM g x WHERE x.k <= 2) FROM h x ORDER BY 1", "1|1 ;; 2|1"},
        });
    }

    @Test
    public void aDerivedTableHidesTheOuterRelationOfItsName() {
        assertCells(new String[][] {
            {"SELECT x.k, (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM (SELECT -1 v) x) FROM h x ORDER BY 1", "1|0 ;; 2|0"},
            {"SELECT x.k, (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM (SELECT v FROM g) x) FROM h x ORDER BY 1",
                "1|2 ;; 2|2"},
            {"SELECT x.k, (SELECT SUM(IFF(v > 0, 1, 0)) FROM (SELECT v FROM g) y) FROM h x ORDER BY 1", "1|2 ;; 2|2"},
            {"SELECT x.k, (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM (SELECT k, -v v FROM h) x) FROM h x ORDER BY 1",
                "1|0 ;; 2|0"},
            {"SELECT x.k, (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM (VALUES (1, -5)) x (k, v)) FROM h x ORDER BY 1",
                "1|0 ;; 2|0"},
        });
    }

    @Test
    public void aCommonTableExpressionHidesTheTableOfItsName() {
        assertCells(new String[][] {
            {"WITH h AS (SELECT -9 v) SELECT (SELECT SUM(IFF(h.v > 0, 1, 0)) FROM h)", "0"},
            {"WITH h AS (SELECT -9 v) SELECT (SELECT SUM(IFF(h.v > 0, 1, 0)) FROM h) FROM g", "0 ;; 0 ;; 0"},
            {"SELECT (WITH h AS (SELECT -9 v) SELECT SUM(IFF(h.v > 0, 1, 0)) FROM h) FROM g", "0 ;; 0 ;; 0"},
            {"WITH h AS (SELECT * FROM g) SELECT (SELECT SUM(IFF(h.v > 0, 1, 0)) FROM h)", "2"},
        });
    }

    @Test
    public void anOuterJoinExtendsARelationWithNulls() {
        assertCells(new String[][] {
            {"SELECT (SELECT SUM(IFF(h.v IS NULL, 1, 0)) FROM g LEFT JOIN h ON g.k = h.k)", "1"},
            {"SELECT (SELECT SUM(IFF(h.v > 0, 1, 0)) FROM g LEFT JOIN h ON g.k = h.k)", "2"},
            {"SELECT (SELECT SUM(IFF(h.v > 0, 1, 5)) FROM h RIGHT JOIN g ON g.k = h.k)", "7"},
            {"SELECT (SELECT COUNT_IF(h.v > 0) FROM h FULL JOIN g ON g.k = h.k)", "2"},
            {"SELECT (SELECT SUM(CASE WHEN h.v > 0 THEN 1 ELSE 5 END) FROM h RIGHT JOIN g ON g.k = h.k)", "7"},
            {"SELECT (SELECT SUM(IFF(g.v > -5, 1, 5)) FROM g LEFT JOIN h ON g.k = h.k)", "3"},
            {"SELECT (SELECT SUM(IFF(h.v IS NULL, 1, 0)) FROM g, h WHERE g.k = h.k(+))", "1"},
            {"SELECT (SELECT SUM(IFF(h.v > 0, 1, 0)) FROM g, h WHERE g.k = h.k(+))", "2"},
            {"SELECT (SELECT SUM(IFF(h.v IS NULL, 1, 0)) FROM g ASOF JOIN h MATCH_CONDITION (g.k < h.k))", "2"},
            {"SELECT (SELECT SUM(IFF(a.v IS NULL, 1, 0)) FROM g c LEFT JOIN (h a JOIN h b ON a.k = b.k) ON a.k = c.k)",
                "1"},
            {"SELECT (SELECT LISTAGG(IFF(h.v > 0, 'y', 'n'), ',') FROM g LEFT JOIN h ON g.k = h.k AND h.v > 100)",
                "n,n,n"},
        });
    }

    @Test
    public void aFilterUnderALimitReadsTheRowByItsAlias() {
        assertCells(new String[][] {
            {"SELECT x.k FROM g x WHERE EXISTS (SELECT 1 FROM h WHERE h.k = x.k) LIMIT 10", "1 ;; 2"},
            {"SELECT x.k FROM g x WHERE NOT EXISTS (SELECT 1 FROM h WHERE h.k = x.k) LIMIT 10", "3"},
            {"SELECT x.k FROM g x WHERE x.k IN (SELECT h.k FROM h WHERE h.k = x.k) LIMIT 1 OFFSET 1", "2"},
            {"SELECT x.k FROM g x WHERE (SELECT SUM(v) FROM h WHERE h.k = x.k) > 3 LIMIT 10", "2"},
            {"SELECT * FROM (SELECT k j FROM g) x WHERE EXISTS (SELECT 1 FROM h WHERE h.k = x.j) LIMIT 1", "1"},
            // The alias is a table's name too, whose columns the subquery does not read.
            {"SELECT h.k FROM g h WHERE EXISTS (SELECT 1 FROM g WHERE g.k = h.k + 2) LIMIT 10", "1"},
            {"SELECT k FROM g WHERE SEQ4() < 1 LIMIT 5", "1"},
        });
    }
}
