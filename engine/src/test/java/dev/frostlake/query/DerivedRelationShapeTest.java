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
 * A correlated subquery over a derived relation of a shape of its own - one that computes over, groups, unites or joins
 * its table, or stands beside another relation - is computed for each of the relation's rows, whether the column it
 * reads is a constant or varies and whatever prunes the relation. Inside an aggregate's argument an IN list and a
 * COALESCE read the outer row as anywhere else, in a value's subquery and an IN's alike. The cells asserted as the
 * engine's answer are its own; every other cell is live-verified.
 */
@AnyCorrelatedSubqueries
public class DerivedRelationShapeTest extends MeasuredCellsTestSupport {

    /** Each derived shape, its exceptions and the agreeing ones. */
    @Test
    public void aDerivedRelationOfItsOwnShape() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE tt (id INT, value VARCHAR)");
        engine.execute("INSERT INTO tt VALUES (1, 'A'), (2, 'B')");
        engine.execute("CREATE OR REPLACE TABLE one (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO one VALUES (5, TRUE)");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 0 AS id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM fz GROUP BY id HAVING 1 = 0) "
                + "fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT fz.id FROM fz JOIN one ON FALSE) fz");
        assertEngineAnswer(
            "",
            "SELECT d.id, (SELECT v FROM g WHERE g.id = d.id) FROM (SELECT * FROM fz WHERE 1 = 0) d, (SELECT * FROM "
                + "one) o");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id AS id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id::INT AS id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT ABS(id) AS id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM fz WHERE 1 = 0 UNION ALL "
                + "SELECT id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM fz GROUP BY id) fz WHERE 1 = 0");
        assertEngineAnswer(
            "",
            "WITH fz AS (SELECT id + 0 AS id FROM test_schema.fz WHERE 1 = 0) SELECT id, (SELECT v FROM g WHERE g.id "
                + "= fz.id) AS x FROM fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id AS id, id + 1 AS k FROM fz WHERE 1 "
                + "= 0) fz");
        assertEngineAnswer(
            "",
            "SELECT d.id, (SELECT v FROM g WHERE g.id = d.id) FROM (SELECT * FROM fz WHERE 1 = 0) d JOIN one o ON "
                + "TRUE");
        assertEngineAnswer(
            "",
            "SELECT d.id, (SELECT v FROM g WHERE g.id = d.id) FROM (SELECT * FROM fz WHERE 1 = 0) d, one o");
        assertEngineAnswer(
            "",
            "SELECT d.id, (SELECT v FROM g WHERE g.id = d.id) FROM one o, (SELECT * FROM fz WHERE 1 = 0) d");
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT 5 AS id FROM fz WHERE 1 = 0) fz",
                ""},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT -id AS id FROM fz WHERE 1 = 0) fz",
                ""},
        });
        assertEngineAnswer(
            "null|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT MAX(id) AS id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT DISTINCT id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM fz WHERE 1 = 0 ORDER BY id) fz");
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 0 AS id FROM fz) fz WHERE 1 = 0",
                ""},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT fz.id FROM fz JOIN one ON fz.id = "
                + "one.id) fz WHERE 1 = 0",
                ""},
        });
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id, b FROM fz WHERE 1 = 0) fz");
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM (SELECT id FROM fz) WHERE 1 = "
                + "0) fz",
                ""},
        });
        assertEngineAnswer(
            "",
            "SELECT fz.id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz, one WHERE 1 = 0");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT v FROM g WHERE g.id = d.id) FROM (SELECT * FROM fz) d, (SELECT * FROM one) o WHERE "
                + "1 = 0",
                ""},
            {"SELECT d.id, (SELECT v FROM g WHERE g.id = d.id + o.id) FROM (SELECT * FROM fz WHERE 1 = 0) d, (SELECT "
                + "* FROM one) o",
                ""},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 0 AS id FROM fz WHERE FALSE) fz",
                ""},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 100 AS id FROM fz WHERE 1 = 0) fz",
                ""},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id * 10 AS id FROM fz WHERE 1 = 0) fz",
                ""},
        });
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM fz WHERE 1 = 0 UNION SELECT "
                + "id FROM fz WHERE 1 = 0) fz");
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 0 AS id FROM fz) fz WHERE FALSE",
                ""},
        });
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id FROM fz GROUP BY id) fz WHERE FALSE");
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 0 AS id FROM fz WHERE id > 100) "
                + "fz",
                ""},
            {"SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT NULL::INT AS id FROM fz WHERE 1 = 0) "
                + "fz",
                ""},
        });
        assertEngineAnswer(
            "5|50 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT id + 0 AS id FROM fz) fz ORDER BY id");
    }

    /** The folds of an IN list, a COALESCE and a settled condition. */
    @Test
    public void foldsInsideAnAggregatesArgument() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE tt (id INT, value VARCHAR)");
        engine.execute("INSERT INTO tt VALUES (1, 'A'), (2, 'B')");
        engine.execute("CREATE OR REPLACE TABLE one (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO one VALUES (5, TRUE)");
        assertCells(new String[][] {
            {"SELECT id, (SELECT MAX(IFF(tt.id IN (fz.id, 1), 'x', value)) FROM tt) AS x FROM fz ORDER BY id",
                "5|x ;; 7|x"},
            {"SELECT id, (SELECT MAX(COALESCE(tt.value, fz.id::VARCHAR)) FROM tt) AS x FROM fz ORDER BY id",
                "5|B ;; 7|B"},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(IFF(tt.id = fz.id, 5, 7)) FROM tt) ORDER BY id",
                "7"},
            {"SELECT id, (SELECT MAX(IFF(tt.id IN (fz.id, 2), 'x', value)) FROM tt) AS x FROM fz ORDER BY id",
                "5|x ;; 7|x"},
            {"SELECT id, (SELECT MAX(COALESCE(fz.id::VARCHAR, tt.value)) FROM tt) AS x FROM fz ORDER BY id",
                "5|5 ;; 7|7", ENGINE_ONLY},
            {"SELECT id, (SELECT MAX(IFF(tt.id = fz.id, 'x', value)) FROM tt) AS x FROM fz ORDER BY id",
                "5|B ;; 7|B"},
            {"SELECT id, (SELECT MAX(IFF(tt.id NOT IN (fz.id, 1), 'x', value)) FROM tt) AS x FROM fz ORDER BY id",
                "5|x ;; 7|x"},
            {"SELECT id, (SELECT MAX(NVL(tt.value, fz.id::VARCHAR)) FROM tt) AS x FROM fz ORDER BY id",
                "5|B ;; 7|B"},
        });
    }
}
