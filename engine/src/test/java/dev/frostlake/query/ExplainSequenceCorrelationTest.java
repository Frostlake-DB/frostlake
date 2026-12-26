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
 * EXPLAIN plans a correlated subquery beside a sequence's NEXTVAL as a run answers it: the plan only looks at the value
 * NEXTVAL would draw, so the sequence does not move, and the run draws one value for each row. The plans and the run's
 * answer are the engine's own; the value the sequence gives next is live-verified.
 */
@AnyCorrelatedSubqueries
public class ExplainSequenceCorrelationTest extends MeasuredCellsTestSupport {

    @Test
    public void anExplainBesideANextvalLeavesTheSequenceWhereItWas() {
        engine.execute("CREATE OR REPLACE TABLE u53 (id INT, v INT)");
        engine.execute("INSERT INTO u53 VALUES (1, 10), (2, 20)");
        engine.execute("CREATE OR REPLACE SEQUENCE s53");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|\"getNextVal_S53\".NEXTVAL, U53.ID + 0, (SELECT v FROM u53 WHERE "
                + "u53.id = d.id)|null|null|null ;; 1|1|[0]|Getnextval|null|null|S53|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U53|null|ID|1|1|1024",
            "EXPLAIN SELECT s53.NEXTVAL n, d.id, (SELECT v FROM u53 WHERE u53.id = d.id) x FROM (SELECT id + 0 "
                + "AS id FROM u53) d");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U53.ID, (SELECT v "
                + "FROM u53 x WHERE x.id = u53.id), \"getNextVal_S53\".NEXTVAL|null|null|null ;; "
                + "1|1|[0]|Getnextval|null|null|S53|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U53|null|ID|1|1|1024",
            "EXPLAIN SELECT u53.id, (SELECT v FROM u53 x WHERE x.id = u53.id) y, s53.NEXTVAL n FROM u53");
        assertCells(new String[][] {
            {"SELECT s53.NEXTVAL", "1"},
        });
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U53.ID, (SELECT v "
                + "FROM u53 x WHERE x.id = u53.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U53|null|ID|1|1|1024",
            "EXPLAIN SELECT u53.id, (SELECT v FROM u53 x WHERE x.id = u53.id) y FROM u53");
        assertEngineAnswer(
            "1|10|2 ;; 2|20|3",
            "SELECT u53.id, (SELECT v FROM u53 x WHERE x.id = u53.id) y, s53.NEXTVAL n FROM u53");
    }
}
