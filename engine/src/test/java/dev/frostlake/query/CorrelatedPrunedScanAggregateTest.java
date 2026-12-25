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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A correlated subquery over a scan its own filter empties is computed for each outer row as over any other: a scalar
 * subquery reading the outer row in its select list, an IN selecting an aggregate of its own beside the outer row -
 * over a scan emptied by FALSE, NULL, a column's values, {@code 1 = 0}, a filter reading the outer row, a HAVING or an
 * empty table - and an EXISTS over such an aggregate under a filter that never holds. The cells asserted as the
 * engine's answer are its own; every other cell is live-verified.
 */
@AnyCorrelatedSubqueries
public class CorrelatedPrunedScanAggregateTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE tt (id INT, value VARCHAR)");
        engine.execute("INSERT INTO tt VALUES (1, 'A'), (2, 'B')");
        engine.execute("CREATE OR REPLACE TABLE em (id INT, v INT, a INT)");
    }

    @Test
    public void anInAggregatingBesideTheOuterRowOverAPrunedScan() {
        assertCells(new String[][] {
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE FALSE)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE 1 = 0)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE g.id > 100)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE NULL)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE g.id = 5 AND FALSE)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT v + fz.id FROM g WHERE FALSE)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT fz.id FROM g WHERE FALSE)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT COUNT(*) + fz.id FROM g WHERE FALSE)",
                "5 ;; 7", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) FROM g WHERE FALSE)", ""},
            {"SELECT id, id IN (SELECT MAX(v) + fz.id FROM g WHERE FALSE) FROM fz ORDER BY id",
                "5|false ;; 7|false", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM em)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g LIMIT 0)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE FALSE GROUP BY g.id)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id NOT IN (SELECT MAX(v) + fz.id FROM g WHERE FALSE) ORDER BY id",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE FALSE LIMIT 0)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE g.id > 100 LIMIT 1)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE g.id > fz.id + 100)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE g.id = 5)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE g.id = 9)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE TRUE)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v + fz.id) FROM g WHERE FALSE)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g HAVING FALSE)", ""},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) + fz.id FROM g WHERE FALSE OR g.id > 100)",
                "", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(v) FROM g WHERE g.id = fz.id AND FALSE)", ""},
        });
    }

    @Test
    public void anExistsAggregatingBesideTheOuterRowUnderAFilterThatNeverHolds() {
        assertCells(new String[][] {
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(v) + fz.id FROM g WHERE FALSE) ORDER BY id",
                "5 ;; 7", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT v + fz.id FROM g WHERE FALSE) ORDER BY id", ""},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(v) + fz.id FROM g WHERE 1 = 0) ORDER BY id",
                "5 ;; 7", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(v) + fz.id FROM g WHERE g.id > 100) ORDER BY id",
                "5 ;; 7", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(v) FROM g WHERE g.id = fz.id AND FALSE) ORDER BY id",
                "5 ;; 7"},
            {"SELECT id FROM fz WHERE EXISTS (SELECT COUNT(*) FROM g WHERE FALSE) ORDER BY id", "5 ;; 7"},
        });
    }

    @Test
    public void aScalarSubqueryReadingTheOuterRowBesideASettledFilter() {
        assertCells(new String[][] {
            {"SELECT id, (SELECT MAX(v) + fz.id FROM g WHERE FALSE) FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT MAX(v) + fz.id FROM g) FROM fz ORDER BY id", "5|65 ;; 7|67"},
            {"SELECT id, (SELECT MAX(v) + fz.id FROM g WHERE 1 = 0) FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT MAX(v) + fz.id FROM g WHERE g.id > 100) FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT v + fz.id FROM g WHERE FALSE) FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT v + fz.id FROM g WHERE 1 = 0) AS x FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT v + fz.id FROM g WHERE g.id > 100) AS x FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT value || fz.id FROM tt WHERE tt.id = fz.id) AS x FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT fz.id FROM g WHERE FALSE) AS x FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT fz.id FROM tt WHERE tt.id = fz.id) AS x FROM fz ORDER BY id",
                "5|null ;; 7|null", ENGINE_ONLY},
            {"SELECT id, (SELECT fz.id FROM g WHERE g.id = 5) AS x FROM fz ORDER BY id",
                "5|5 ;; 7|7", ENGINE_ONLY},
            {"SELECT id, (SELECT MAX(v) + fz.id FROM g WHERE g.id = 5) AS x FROM fz ORDER BY id",
                "5|55 ;; 7|57", ENGINE_ONLY},
            {"SELECT id, (SELECT MAX(v) + fz.id FROM g WHERE TRUE) AS x FROM fz ORDER BY id",
                "5|65 ;; 7|67", ENGINE_ONLY},
        });
    }
}
