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
 * The correlated subqueries an engine answers by default ({@code query.correlatedSubqueries=restricted}): a value's
 * subquery that aggregates the rows its filter picks, an EXISTS, an IN and a comparison with ANY or ALL. A value's
 * subquery with no aggregate, with a GROUP BY, a LIMIT, a DISTINCT or a UNION ALL, one that aggregates the outer row
 * beside its own, one fed to a table function and an EXISTS with a LIMIT are refused where they stand, and a lateral
 * subquery drops the outer rows it answers none for under every join.
 */
public class RestrictedCorrelatedSubqueryTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE ft (id INT, b BOOLEAN, w INT, t VARCHAR)");
        engine.execute("INSERT INTO ft VALUES (1, TRUE, 10, 'a'), (2, FALSE, 20, 'b'), (3, NULL, NULL, NULL)");
        engine.execute("CREATE OR REPLACE TABLE gt (id INT, v INT)");
        engine.execute("INSERT INTO gt VALUES (1, 50), (2, -5), (4, 7)");
    }

    @Test
    public void aShapeTheAccountDoesNotPlanIsRefusedWhereItStands() {
        assertCells(new String[][] {
            {"SELECT id, (SELECT v FROM gt g WHERE g.id > f.id) AS x FROM ft f ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT v FROM gt g WHERE g.id = f.id AND g.v > 0) AS x FROM ft f ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT v + 1 FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT v FROM gt g WHERE g.id = f.id + 1) AS x FROM ft f ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT v FROM gt g WHERE g.id = f.id LIMIT 1) AS x FROM ft f ORDER BY id", unsupportedAt(12)},
            {"SELECT id FROM ft f WHERE (SELECT v FROM gt g WHERE g.id = f.id) = 50", unsupportedAt(27)},
            {"SELECT id FROM ft f QUALIFY ROW_NUMBER() OVER (ORDER BY (SELECT v FROM gt g WHERE g.id = f.id)) = 1",
                unsupportedAt(57)},
            {"SELECT id, (SELECT COUNT(*) FROM TABLE(FLATTEN(ARRAY_CONSTRUCT(f.id, 2)))) AS x FROM ft f ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(v + f.w) FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(v) FROM gt g WHERE g.id = f.id GROUP BY g.id) AS x FROM ft f ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT v FROM gt g WHERE g.id = f.id ORDER BY v LIMIT 1) AS x FROM ft f ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT DISTINCT v FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id FROM ft f WHERE EXISTS (SELECT 1 FROM gt g WHERE g.id > f.id LIMIT 1) ORDER BY id",
                unsupportedAt(26)},
            {"SELECT id, (SELECT MAX(v) FROM gt g WHERE g.id = f.id UNION ALL SELECT 1 WHERE FALSE) AS x FROM "
                + "ft f ORDER BY id", unsupportedAt(12)},
        });
    }

    @Test
    public void anAggregateAndAMembershipOverTheMatchingRowsAreAnswered() {
        assertCells(new String[][] {
            {"SELECT id, w NOT IN (SELECT v FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id",
                "1|true ;; 2|true ;; 3|true"},
            {"SELECT id, w = ANY (SELECT v FROM gt g WHERE g.id > f.id) AS x, w <> ALL (SELECT v FROM gt g "
                + "WHERE g.id > f.id) AS y FROM ft f ORDER BY id", "1|false|true ;; 2|false|true ;; 3|false|null"},
            {"SELECT COUNT(*) FROM ft f WHERE EXISTS (SELECT 1 FROM gt g WHERE g.id::VARIANT = f.id)", "2"},
            {"SELECT id, (SELECT SUM(v) FROM gt g WHERE g.id > f.id) AS x FROM ft f ORDER BY id", "1|2 ;; 2|7 ;; 3|7"},
            {"SELECT id, (SELECT COUNT(*) FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id",
                "1|1 ;; 2|1 ;; 3|0"},
            {"SELECT id, (SELECT MAX(v) FROM gt g WHERE g.id = f.id AND g.v > 0) AS x FROM ft f ORDER BY id",
                "1|50 ;; 2|null ;; 3|null"},
            {"SELECT id, (SELECT ANY_VALUE(v) FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id",
                "1|50 ;; 2|-5 ;; 3|null"},
            {"SELECT id, (SELECT LISTAGG(v, ',') FROM gt g WHERE g.id <= f.id) AS x FROM ft f ORDER BY id",
                "1|50 ;; 2|50,-5 ;; 3|50,-5"},
            {"SELECT id, EXISTS (SELECT 1 FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id",
                "1|true ;; 2|true ;; 3|false"},
            {"SELECT id FROM ft f WHERE EXISTS (SELECT 1 FROM gt g WHERE g.id = f.id) OR f.id = 3 ORDER BY id",
                "1 ;; 2 ;; 3"},
            {"SELECT id FROM ft f WHERE NOT EXISTS (SELECT 1 FROM gt g WHERE g.id = f.id AND g.v > f.w) ORDER BY id",
                "2 ;; 3"},
            {"SELECT id FROM ft f WHERE w > ALL (SELECT v FROM gt g WHERE g.id = f.id) ORDER BY id", "2 ;; 3"},
            {"SELECT CASE WHEN f.id > 1 THEN (SELECT MAX(v) FROM gt g WHERE g.id = f.id) END AS x FROM ft f "
                + "ORDER BY f.id", "null ;; -5 ;; null"},
            {"SELECT f.id, SUM((SELECT MAX(v) FROM gt g WHERE g.id = f.id)) AS x FROM ft f GROUP BY f.id ORDER BY 1",
                "1|50 ;; 2|-5 ;; 3|null"},
            {"SELECT id FROM ft f ORDER BY (SELECT MAX(v) FROM gt g WHERE g.id = f.id), id", "2 ;; 1 ;; 3"},
            {"SELECT id, (SELECT x FROM (SELECT MAX(v) AS x FROM gt g WHERE g.id = f.id)) AS x FROM ft f ORDER BY id",
                "1|50 ;; 2|-5 ;; 3|null"},
            {"SELECT id, (SELECT f.w) AS x FROM ft f ORDER BY id", "1|10 ;; 2|20 ;; 3|null"},
        });
    }

    /** The outer row beside the aggregate of a filtered subquery; the account's own answer is not known. */
    @Test
    public void theOuterRowBesideAnAggregateOfFilteredRowsIsRefused() {
        assertEngineAnswer(unsupportedAt(12),
            "SELECT id, (SELECT MAX(v) + f.w FROM gt g WHERE g.id = f.id) AS x FROM ft f ORDER BY id");
    }

    @Test
    public void aRefusedUpdateChangesNothingAndAnAnsweredOneAndADeleteRun() {
        assertAnswer(unsupportedAt(21), "UPDATE ft f SET b = (SELECT v FROM gt g WHERE g.id = f.id) > 0");
        assertAnswer("1|true ;; 2|false ;; 3|null", "SELECT id, b FROM ft ORDER BY id");
        engine.execute("UPDATE ft f SET w = (SELECT MAX(v) FROM gt g WHERE g.id = f.id)");
        assertAnswer("1|50 ;; 2|-5 ;; 3|null", "SELECT id, w FROM ft ORDER BY id");
        engine.execute("DELETE FROM ft f WHERE EXISTS (SELECT 1 FROM gt g WHERE g.id = f.id)");
        assertAnswer("3", "SELECT id FROM ft ORDER BY id");
        assertAnswer("", "SELECT f.id, l.v FROM ft f RIGHT JOIN LATERAL (SELECT v FROM gt g WHERE g.id = f.id) l "
            + "ORDER BY 1");
    }

    @Test
    public void aLateralSubqueryDropsTheRowsItAnswersNoneFor() {
        assertCells(new String[][] {
            {"SELECT f.id, x.value FROM ft f LEFT JOIN LATERAL FLATTEN(INPUT => IFF(f.id = 1, "
                + "ARRAY_CONSTRUCT(7), NULL)) x ORDER BY 1", "1|7"},
            {"SELECT f.id, l.v FROM ft f FULL JOIN LATERAL (SELECT v FROM gt g WHERE g.id = f.id) l ON TRUE ORDER BY 1",
                "1|50 ;; 2|-5"},
            {"SELECT f.id, l.z FROM ft f LEFT JOIN LATERAL (SELECT 1 AS z WHERE f.id > 2) l ORDER BY 1", "3|1"},
        });
        assertEngineAnswer("1|50 ;; 2|-5", "SELECT f.id, l.v FROM ft f "
            + "LEFT JOIN LATERAL (SELECT v FROM gt g WHERE g.id = f.id) l ORDER BY 1");
        assertEngineAnswer("1|50 ;; 2|-5", "SELECT f.id, l.v FROM ft f "
            + "FULL JOIN LATERAL (SELECT v FROM gt g WHERE g.id = f.id) l ORDER BY 1");
        assertEngineAnswer("1|50 ;; 2|-5 ;; 3|null", "SELECT f.id, l.v FROM ft f "
            + "LEFT JOIN LATERAL (SELECT v FROM gt g WHERE g.id = f.id) l ON TRUE ORDER BY 1");
    }

    /** An ordering key's subquery reads the row by its relation's alias, over one relation and over a join. */
    @Test
    public void aSubqueryInAnOrderingKeyReadsTheRowByItsAlias() {
        assertAnswer("2 ;; 1 ;; 3",
            "SELECT id FROM ft f ORDER BY (SELECT MAX(v) FROM gt g WHERE g.id = f.id), id");
        assertEngineAnswer("3 ;; 1",
            "SELECT id FROM ft f ORDER BY (SELECT MAX(v) FROM gt g WHERE g.id = f.id) DESC LIMIT 2");
        assertEngineAnswer("2 ;; 1", "SELECT f.id FROM ft f JOIN gt h ON h.id = f.id "
            + "ORDER BY (SELECT MAX(v) FROM gt g WHERE g.id = f.id)");
    }
}
