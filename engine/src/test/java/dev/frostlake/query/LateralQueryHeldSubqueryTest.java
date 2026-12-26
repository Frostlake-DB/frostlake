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
 * A LATERAL query is run for each row to its left, and the subqueries it holds are planned as joins: one that reads
 * the row to the left itself, a membership of a value of that row in a lateral query with no FROM, and an IN that
 * reads the lateral query's own relation under its aggregate are refused with no place, where one that reads nothing
 * outside itself and an EXISTS over the lateral query's own relation are answered.
 */
public class LateralQueryHeldSubqueryTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE u (k INT, v VARCHAR)");
        engine.execute("INSERT INTO u VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        engine.execute("CREATE TABLE t (id VARCHAR, arr ARRAY, n INT)");
        engine.execute("INSERT INTO t SELECT 'p1', [1], 2 UNION ALL SELECT 'p2', [2], 3 UNION ALL SELECT 'p3', "
            + "[3], NULL");
    }

    @Test
    public void aSubqueryTwoLevelsFromTheRowItReadsIsRefused() {
        assertCells(new String[][] {
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT (SELECT MAX(z.k) FROM u z WHERE z.k <= y.k) m) l ORDER "
                + "BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y JOIN LATERAL (SELECT (SELECT MAX(z.k) FROM u z WHERE z.k <= y.k) m) l "
                + "ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT y.k IN (SELECT z.k + 1 FROM u z) m) l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.c FROM u y, LATERAL (SELECT COUNT(*) c FROM u z WHERE z.k IN (SELECT w.k FROM u w "
                + "WHERE w.k >= y.k)) l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT z.k m FROM u z WHERE EXISTS (SELECT 1 FROM u w WHERE "
                + "w.k = y.k)) l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT 1 m WHERE y.k IN (SELECT w.k FROM u w)) l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT 1 m WHERE EXISTS (SELECT 1 FROM u w WHERE w.k = y.k)) "
                + "l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT z.k m FROM u z WHERE z.k = (SELECT MAX(w.k) FROM u w "
                + "WHERE w.k <= y.k)) l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT MAX(z.k) m FROM u z WHERE z.k IN (SELECT w.k FROM u w "
                + "WHERE w.k = z.k)) l ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT x.id, (SELECT SUM(l.m) FROM u y, LATERAL (SELECT (SELECT MAX(z.k) FROM u z WHERE z.k <= "
                + "y.k) m) l) FROM t x",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
        });
    }

    @Test
    public void theOthersAreAnswered() {
        assertCells(new String[][] {
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT (SELECT MAX(z.k) FROM u z) m) l ORDER BY 1",
                "1|3 ;; 2|3 ;; 3|3"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT y.k + (SELECT MAX(z.k) FROM u z) m) l ORDER BY 1",
                "1|4 ;; 2|5 ;; 3|6"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT z.k m FROM u z WHERE z.k = y.k AND EXISTS (SELECT 1 "
                + "FROM u w WHERE w.k = z.k)) l ORDER BY 1",
                "1|1 ;; 2|2 ;; 3|3"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT z.k m FROM u z WHERE z.k IN (SELECT w.k FROM u w) AND "
                + "z.k = y.k) l ORDER BY 1",
                "1|1 ;; 2|2 ;; 3|3"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT 1 m WHERE y.k = (SELECT MAX(w.k) FROM u w)) l ORDER BY "
                + "1",
                "3|1"},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT (SELECT y.k) m) l ORDER BY 1",
                "1|1 ;; 2|2 ;; 3|3"},
        });
    }

    @Test
    public void aNameTheSubqueryOrTheLateralQueryAnswersIsNotTheLeftRows() {
        assertCells(new String[][] {
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT (SELECT MAX(k) FROM u) m) l ORDER BY 1",
                "1|3 ;; 2|3 ;; 3|3", ENGINE_ONLY},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT z.k m FROM u z WHERE z.k = y.k AND EXISTS (SELECT 1 "
                + "FROM t WHERE t.n = k)) l ORDER BY 1",
                "2|2 ;; 3|3", ENGINE_ONLY},
            {"SELECT y.k, l.m FROM u y, LATERAL (SELECT (SELECT MAX(y.n) FROM t y) m) l ORDER BY 1",
                "1|3 ;; 2|3 ;; 3|3", ENGINE_ONLY},
        });
    }

    @Test
    public void anAggregateOrAnExistsKeyedByTheLeftRowIsRefused() {
        assertCells(new String[][] {
            {"SELECT * FROM u o, LATERAL (SELECT (SELECT MAX(v) FROM u g WHERE g.k = o.k) AS m)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
            {"SELECT * FROM u o, LATERAL (SELECT EXISTS (SELECT 1 FROM u g WHERE g.k = o.k) AS m)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated"},
        });
    }
}
