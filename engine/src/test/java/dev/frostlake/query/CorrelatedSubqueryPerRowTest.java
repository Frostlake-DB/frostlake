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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * A correlated subquery is computed for each outer row, whatever its shape: a filter that compares otherwise than
 * by equality, an item computed from the outer row, a LIMIT, a DISTINCT, a GROUP BY, a HAVING, a set operation, a
 * window, a subquery of its own that reads the outer row, and wherever it stands - a select list, a WHERE, a join's
 * ON, a GROUP BY, an ORDER BY, under an aggregate, in an UPDATE's SET and a DELETE's WHERE. A value's subquery over
 * no row is NULL, a count over no row is 0, and one that yields more than one row for a row is refused as that row is
 * read. A derived table of the outer FROM still reads no row beside it.
 */
@AnyCorrelatedSubqueries
public class CorrelatedSubqueryPerRowTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        Assumptions.assumeFalse(isLiveSnowflake(),
            "an account that refuses these shapes answers as RestrictedCorrelatedSubqueryTest has it");
    }

    private void seedPairs() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE tt (id INT, value VARCHAR)");
        engine.execute("INSERT INTO tt VALUES (1, 'A'), (2, 'B')");
    }

    private void seedRepeatedKey() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60), (6, 61)");
        engine.execute("CREATE OR REPLACE TABLE h (id INT, w INT)");
        engine.execute("INSERT INTO h VALUES (5, 1), (7, 2)");
    }

    private void assertRuns(final String sql) {
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql);
    }

    @Test
    public void aValueSubqueryOfAnyFilterOrItemIsComputedForEachRow() {
        seedPairs();
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id > fz.id) AS x FROM fz ORDER BY id", "5|60 ;; 7|null"},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id AND g.v > 0) AS x FROM fz ORDER BY id", "5|50 ;; 7|null"},
            {"SELECT id, (SELECT v + 1 FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id", "5|51 ;; 7|null"},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id + 1) AS x FROM fz ORDER BY id", "5|60 ;; 7|null"},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id LIMIT 1) AS x FROM fz ORDER BY id", "5|50 ;; 7|null"},
            {"SELECT id FROM fz WHERE (SELECT v FROM g WHERE g.id = fz.id) = 50", "5"},
            {"SELECT d.id, (SELECT v FROM g WHERE g.id = d.id) x FROM (SELECT id + 0 AS id FROM fz) d ORDER BY 1",
                "5|50 ;; 7|null"},
        });
    }

    @Test
    public void anAggregateReadsTheOuterRowInItsArgumentAndItsFilter() {
        seedPairs();
        assertCells(new String[][] {
            {"SELECT id, (SELECT MAX(fz.id + g.v) FROM g) AS x FROM fz ORDER BY id", "5|65 ;; 7|67"},
            {"SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id + g.v) FROM g) ORDER BY id", "5 ;; 7"},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(fz.id + g.v) FROM g) ORDER BY id", ""},
            {"SELECT id, (SELECT MAX(CASE WHEN b THEN 'x' ELSE value END) FROM tt) AS x FROM fz ORDER BY id",
                "5|x ;; 7|B"},
            {"SELECT id, (SELECT COUNT(*) FROM g WHERE g.id >= fz.id) AS x FROM fz ORDER BY id", "5|2 ;; 7|0"},
            {"SELECT id, (SELECT SUM(v) FROM g WHERE g.id <> fz.id) AS x FROM fz ORDER BY id", "5|60 ;; 7|110"},
        });
    }

    @Test
    public void aSetValueReadsTheTargetsRowAndASecondRowIsRefusedWhenRead() {
        seedPairs();
        assertRuns("UPDATE fz SET b = (SELECT v FROM g WHERE g.id = fz.id) > 0");
        assertEngineAnswer("5|true ;; 7|null", "SELECT id, b FROM fz ORDER BY id");
        engine.execute("INSERT INTO g VALUES (5, 51)");
        assertAnswer("REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id");
    }

    @Test
    public void aLimitedGroupedOrUnitedSubqueryIsComputedForEachRow() {
        seedRepeatedKey();
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id > fz.id ORDER BY v DESC LIMIT 1) AS x FROM fz ORDER BY id",
                "5|61 ;; 7|null"},
            {"SELECT id, (SELECT DISTINCT g.id FROM g WHERE g.id > fz.id) AS x FROM fz ORDER BY id", "5|6 ;; 7|null"},
            {"SELECT id, (SELECT MAX(v) FROM g WHERE g.id > fz.id GROUP BY g.id) AS x FROM fz ORDER BY id",
                "5|61 ;; 7|null"},
            {"SELECT id, (SELECT MAX(v) FROM g WHERE g.id >= fz.id HAVING MAX(v) > fz.id) AS x FROM fz ORDER BY id",
                "5|61 ;; 7|null"},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id UNION ALL SELECT w FROM h WHERE h.id = fz.id + 100) AS x "
                + "FROM fz ORDER BY id", "5|50 ;; 7|null"},
            {"SELECT id, (SELECT (SELECT MAX(w) FROM h WHERE h.id = fz.id) + MIN(v) FROM g WHERE g.id >= fz.id) AS x "
                + "FROM fz ORDER BY id", "5|51 ;; 7|null"},
            {"SELECT id, (SELECT SUM(v) OVER () FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id", "5|50 ;; 7|null"},
            {"SELECT id, (SELECT LISTAGG(v, ',') WITHIN GROUP (ORDER BY v) FROM g WHERE g.id > fz.id) AS x FROM fz "
                + "ORDER BY id", "5|60,61 ;; 7|"},
            {"SELECT id, ARRAY_SIZE((SELECT ARRAY_AGG(v) FROM g WHERE g.id > fz.id)) AS x FROM fz ORDER BY id",
                "5|2 ;; 7|0", ENGINE_ONLY},
        });
    }

    @Test
    public void aGroupedSubquerysHavingAndOrderingReadTheOuterRow() {
        seedRepeatedKey();
        assertCells(new String[][] {
            {"SELECT id, (SELECT SUM(v) FROM g HAVING SUM(g.id + fz.id) > 35) AS x FROM fz ORDER BY id",
                "5|null ;; 7|171", ENGINE_ONLY},
            {"SELECT id, (SELECT SUM(v) FROM g GROUP BY fz.id HAVING COUNT(*) > 1) AS x FROM fz ORDER BY id",
                "5|171 ;; 7|171", ENGINE_ONLY},
            {"SELECT id, (SELECT SUM(v) FROM g GROUP BY g.id + fz.id HAVING COUNT(*) > 1) AS x FROM fz ORDER BY id",
                "5|121 ;; 7|121", ENGINE_ONLY},
            {"SELECT id, (SELECT SUM(v) FROM g GROUP BY g.id ORDER BY MAX(v + fz.id) DESC LIMIT 1) AS x FROM fz "
                + "ORDER BY id", "5|121 ;; 7|121", ENGINE_ONLY},
            {"SELECT id FROM fz WHERE EXISTS (SELECT 1 FROM g HAVING MAX(fz.id + g.v) > 67) ORDER BY id",
                "7", ENGINE_ONLY},
        });
    }

    @Test
    public void theSubqueryIsComputedWhereverItStands() {
        seedRepeatedKey();
        assertCells(new String[][] {
            {"SELECT id, CASE WHEN b THEN (SELECT MIN(v) FROM g WHERE g.id > fz.id) ELSE COALESCE((SELECT MAX(w) FROM "
                + "h WHERE h.id < fz.id), -1) END AS x FROM fz ORDER BY id", "5|60 ;; 7|1"},
            {"SELECT fz.id, h.w, (SELECT COUNT(*) FROM g WHERE g.id > fz.id AND g.v > h.w) AS x FROM fz JOIN h ON "
                + "h.id = fz.id ORDER BY 1", "5|1|2 ;; 7|2|0"},
            {"SELECT fz.id, h.w FROM fz JOIN h ON h.w = (SELECT COUNT(*) FROM g WHERE g.id > fz.id) ORDER BY 1",
                "5|2"},
            {"SELECT id FROM fz WHERE b OR (SELECT COUNT(*) FROM g WHERE g.id > fz.id) > 5 ORDER BY id", "5"},
            {"SELECT id FROM fz WHERE id IN (SELECT g.id FROM g WHERE g.v > fz.id * 10) ORDER BY id", ""},
            {"SELECT id FROM fz WHERE id NOT IN (SELECT g.id FROM g WHERE g.v > fz.id * 10) ORDER BY id", "5 ;; 7"},
            {"SELECT id FROM fz WHERE id > ALL (SELECT g.id FROM g WHERE g.v > fz.id * 10) ORDER BY id", "7"},
            {"SELECT MAX((SELECT MIN(v) FROM g WHERE g.id > fz.id)) FROM fz", "60"},
            {"SELECT b, COUNT(*) FROM fz GROUP BY b, (SELECT MIN(v) FROM g WHERE g.id > fz.id) ORDER BY 1",
                "false|1 ;; true|1"},
            {"SELECT id FROM fz ORDER BY (SELECT MIN(v) FROM g WHERE g.id > fz.id) NULLS FIRST", "7 ;; 5"},
            {"SELECT id, (SELECT v FROM g WHERE g.id > fz.id) AS x FROM fz WHERE id = 5",
                "REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row"},
            {"SELECT id, d.c FROM fz, (SELECT COUNT(*) c FROM g WHERE g.id > fz.id) d ORDER BY id",
                "REFUSED SQL compilation error: error line 1 at position 63 | invalid identifier 'FZ.ID'"},
        });
        assertRuns("DELETE FROM h WHERE w > (SELECT COUNT(*) FROM g WHERE g.id > h.id)");
        assertEngineAnswer("5|1", "SELECT id, w FROM h ORDER BY id");
    }
}
