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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A value's subquery joined by one equality - one column of one table, read where another of its columns equals a
 * column of the outer row - is the matching row's value and NULL where none matches: in a select list, inside an
 * expression, under an aggregate of a HAVING or an ORDER BY, over a join or a derived relation, in a WHERE and in DML.
 * Several matching rows for an outer row that is read fail, {@code SUBQUERY EXECUTION ERROR: Produced more than one
 * row}. An aggregate's argument may read the outer row, and so may the query of an EXISTS or an IN. The cells asserted
 * as the engine's answer are its own; every other cell is live-verified.
 */
@AnyCorrelatedSubqueries
public class OneEqualityJoinedSubqueryTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        Assumptions.assumeFalse(isLiveSnowflake(),
            "an account that refuses these shapes answers as RestrictedCorrelatedSubqueryTest has it");
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE tt (id INT, value VARCHAR)");
        engine.execute("INSERT INTO tt VALUES (1, 'A'), (2, 'B')");
        engine.execute("CREATE OR REPLACE TABLE one AS SELECT 1 n");
    }

    @Test
    public void theJoinIsAnsweredAsAValue() {
        assertAnswer(
            "5|55 ;; 7|null",
            "SELECT id, fz.id + (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id");
        assertAnswer(
            "",
            "SELECT fz.id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz, one WHERE 1 = 0");
        assertAnswer(
            "7",
            "SELECT id FROM fz GROUP BY id HAVING MAX((SELECT g.v FROM g WHERE g.id = fz.id)) IS NULL ORDER BY id");
        assertAnswer(
            "null|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM (SELECT MAX(id) AS id FROM fz WHERE 1 = 0) fz");
        assertEngineAnswer(
            "5|50 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE fz.id = g.id) AS x FROM fz ORDER BY id");
        assertEngineAnswer(
            "5|50|1 ;; 7|null|1",
            "SELECT fz.id, (SELECT v FROM g WHERE g.id = fz.id) AS x, n FROM fz, one ORDER BY 1");
        assertEngineAnswer(
            "5|50 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = d.id) AS x FROM (SELECT id + 0 AS id FROM fz) d ORDER BY id");
    }

    @Test
    public void severalMatchingRowsAreRefusedWhenTheRowIsRead() {
        engine.execute("INSERT INTO g VALUES (5, 51)");
        assertAnswer("REFUSED SUBQUERY EXECUTION ERROR: Produced more than one row",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id");
        assertEngineAnswer(
            "7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz WHERE id = 7");
        assertEngineAnswer(
            "",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id) AS x FROM fz WHERE 1 = 0");
    }

    @Test
    public void anAggregateReadsTheOuterRowInAnIffCondition() {
        assertAnswer(
            "5|x ;; 7|B",
            "SELECT id, (SELECT MAX(IFF(b, 'x', value)) FROM tt) AS x FROM fz ORDER BY id");
        assertAnswer(
            "5|x ;; 7|B",
            "SELECT id, (SELECT MAX(IFF(tt.id + 4 = fz.id, 'x', value)) FROM tt) AS x FROM fz ORDER BY id");
        assertAnswer(
            "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT AVG(fz.id + g.id) FROM g)");
        assertEngineAnswer("5|5 ;; 7|B",
            "SELECT id, (SELECT MAX(IFF(b, fz.id::VARCHAR, value)) FROM tt) AS x FROM fz ORDER BY id");
        assertAnswer("5|65 ;; 7|67",
            "SELECT id, (SELECT MAX(fz.id + g.v) FROM g) AS x FROM fz ORDER BY id");
        assertAnswer("",
            "SELECT id FROM fz WHERE id IN (SELECT MAX(fz.id + g.v) FROM g) ORDER BY id");
    }

    @Test
    public void everyOtherShapeAndPlaceIsAnswered() {
        assertAnswer("5|60 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id > fz.id) AS x FROM fz ORDER BY id");
        assertAnswer("5|50 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id AND g.v > 0) AS x FROM fz ORDER BY id");
        assertAnswer("5|60 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id + 1) AS x FROM fz ORDER BY id");
        assertAnswer("5|51 ;; 7|null",
            "SELECT id, (SELECT v + 1 FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id");
        assertAnswer("5|50 ;; 7|null",
            "SELECT id, (SELECT v FROM g WHERE g.id = fz.id LIMIT 1) AS x FROM fz ORDER BY id");
        assertEngineAnswer("5|50 ;; 7|null",
            "SELECT id, (SELECT DISTINCT v FROM g WHERE g.id = fz.id) AS x FROM fz ORDER BY id");
        assertEngineAnswer("5|null ;; 7|null",
            "SELECT id, (SELECT g.v FROM g JOIN tt ON tt.id = g.id WHERE g.id = fz.id) AS x FROM fz ORDER BY id");
        assertAnswer("5",
            "SELECT id FROM fz WHERE (SELECT v FROM g WHERE g.id = fz.id) = 50");
        assertAnswer("2|0",
            "UPDATE fz SET b = (SELECT v FROM g WHERE g.id = fz.id) > 0");
    }
}
