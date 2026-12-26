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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whole plans over small tables, one of which holds a NULL: a condition the tables' least and greatest values prove is
 * in no plan and one they exclude reads nothing, a condition over one table stands below its join, the subqueries of a
 * WHERE are steps or counts of their own, a set operation leaves out the operand that reads no row, and a MERGE joins
 * its target by its ON.
 */
public class ExplainProvedAndMergedPlansTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE TEMPORARY TABLE e1 (n INT)");
        engine.execute("INSERT INTO e1 VALUES (1), (2)");
        engine.execute("CREATE TEMPORARY TABLE e2 (n INT)");
        engine.execute("INSERT INTO e2 VALUES (1), (2), (3)");
        engine.execute("CREATE TEMPORARY TABLE e3 (n INT)");
        engine.execute("INSERT INTO e3 VALUES (NULL), (2)");
        engine.execute("CREATE TEMPORARY TABLE e0 (n INT)");
        engine.execute("CREATE TEMPORARY TABLE w1 (n INT, v VARCHAR)");
        engine.execute("INSERT INTO w1 VALUES (1, 'a'), (2, 'b'), (3, 'c')");
    }

    @Test
    public void aConditionAndTheSubqueriesBesideIt() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "2|0|null|Result|null|null|E1.N|null|null|null ;; 2|1|[0]|Filter|null|null|Subquery(Step1) > "
            + "0|null|null|null ;; 2|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2)");
        assertAnswer("{\"GlobalStats\":{\"partitionsTotal\":1,\"partitionsAssigned\":1,\"bytesAssigned\":1024},\""
            + "Operations\":[[{\"id\":0,\"operation\":\"Result\"},{\"id\":1,\"operation\":\"Generator\",\"expressions\""
            + ":[\"1\"],\"parentOperators\":[0]}],[{\"id\":0,\"operation\":\"Result\",\"expressions\":[\"E1.N\"]},{\"id"
            + "\":1,\"operation\":\"Filter\",\"expressions\":[\"Subquery(Step1) > "
            + "0\"],\"parentOperators\":[0]},{\"id\":2,\"operation\":\"TableScan\",\"objects\":[\"TEST_DB.TEST_SCHEMA.E"
            + "1\"],\"expressions\":[\"N\"],\"partitionsAssigned\":1,\"partitionsTotal\":1,\"bytesAssigned\":1024,\"par"
            + "entOperators\":[1]}]]}",
            "EXPLAIN USING JSON SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2)");
        assertAnswer("GlobalStats: |     partitionsTotal=1 |     partitionsAssigned=1 |     bytesAssigned=1024 | "
            + "Operations: | 1:0     ->Result   | 1:1          ->Generator  1   | 2:0     ->Result  E1.N   | 2:1       "
            + "   ->Filter  Subquery(Step1) > 0   | 2:2               ->TableScan  TEST_DB.TEST_SCHEMA.E1  N  "
            + "{partitionsTotal=1, partitionsAssigned=1, bytesAssigned=1024} | ",
            "EXPLAIN USING TEXT SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "2|0|null|Result|null|null|E1.N|null|null|null ;; 2|1|[0]|Filter|null|null|(Subquery(Step1) > 0) AND "
            + "(E1.N > 1)|null|null|null ;; 2|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE n > 1 AND EXISTS (SELECT 1 FROM E2)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "2|0|null|Result|null|null|E1.N|null|null|null ;; 2|1|[0]|Filter|null|null|(RowCount(ConstantSubquery0) "
            + "> 0) AND (Subquery(Step1) > 0)|null|null|null ;; "
            + "2|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2) AND EXISTS (SELECT 1 FROM E3)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|1|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null",
            "EXPLAIN SELECT 1 WHERE 5 NOT IN (SELECT n FROM E1)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Limit|null|null|rowCount: 1|null|null|null ;; "
            + "1|2|[1]|Aggregate|null|null|groupKeys: [E1.N]|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 2|0|null|Result|null|null|1|null|null|null "
            + ";; 2|1|[0]|Filter|null|null|Subquery(Step1) > 0|null|null|null ;; "
            + "2|2|[1]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN SELECT 1 WHERE EXISTS (SELECT n, COUNT(*) FROM E1 GROUP BY n)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null ;; "
            + "2|0|null|Result|null|null|1|null|null|null ;; 2|1|[0]|Filter|null|null|Subquery(Step1) > "
            + "0|null|null|null ;; 2|2|[1]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN SELECT 1 WHERE EXISTS (SELECT 1 FROM E1 LIMIT 0)");
    }

    @Test
    public void conditionsTheStatisticsProve() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E3.N|null|null|null ;; 1|1|[0]|Filter|null|null|E3.N > 0|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E3 WHERE n > 0");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E3.N|null|null|null ;; 1|1|[0]|Filter|null|null|E3.N IS NULL|null|null|null "
            + ";; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E3 WHERE n IS NULL");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E1.N = "
            + "E2.N)|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; "
            + "1|3|[1]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT E1.n FROM E1 JOIN E2 ON E1.n = E2.n WHERE E1.n > 0");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; "
            + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM (SELECT n FROM E1) WHERE n > 0");
    }

    @Test
    public void aUnionLeavesOutTheOperandThatReadsNoRow() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|UNION_ALL(E2.N, E1.N)|null|null|null ;; "
            + "1|1|[0]|UnionAll|null|null|null|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024 ;; "
            + "1|3|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE 1 = 2 UNION ALL SELECT n FROM E2 UNION ALL SELECT n FROM E1");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E2.N|null|null|null ;; 1|1|[0]|Aggregate|null|null|groupKeys: "
            + "[E2.N]|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE 1 = 2 UNION SELECT n FROM E2");
    }

    @Test
    public void aDeleteAndAnUpdateOfEveryRow() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|0|0 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|null|1|0|0",
            "EXPLAIN DELETE FROM E1 WHERE n > 0");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows updated, number of multi-joined rows updated|null|null|null ;; "
            + "1|1|[0]|Update|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|null|1|1|1024",
            "EXPLAIN UPDATE E1 SET n = 3 WHERE n > 0");
    }

    @Test
    public void aMergeJoinsItsTargetByItsOn() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|0|0 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N = 1|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|0|0 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO E3 USING VALUES (1) s (x) ON E3.n = s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|E1.N = 1|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO E1 USING VALUES (1) s (x) ON E1.n = s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (E3.N = E1.N)|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N IS "
            + "NOT NULL|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024 ;; "
            + "1|5|[2]|JoinFilter|null|null|joinKey: (E3.N = E1.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO E3 USING E1 ON E3.n = E1.n WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E2|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[2]|JoinFilter|null|null|joinKey: (E1.N "
            + "= E2.N)|null|null|null ;; 1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN MERGE INTO E2 USING E1 ON E2.n = E1.n WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (E3.N = E1.N)|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N IS "
            + "NOT NULL|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024 ;; "
            + "1|5|[2]|JoinFilter|null|null|joinKey: (E3.N = E1.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO E3 USING (SELECT n FROM E1) s ON E3.n = s.n WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N > 1|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO E3 USING VALUES (1) s (x) ON E3.n > s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|0|0 ;; 1|0|null|Result|null|null|number of "
            + "rows updated|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N = 1|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|0|0 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO E3 USING VALUES (1) s (x) ON E3.n = s.x WHEN MATCHED THEN UPDATE SET n = s.x");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows inserted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|AntiJoin|null|null|joinKey: (S.X = E3.N)|null|null|null ;; "
            + "1|3|[2]|ValuesClause|null|null|(1)|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (S.X = "
            + "E3.N)|null|null|null ;; 1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024",
            "EXPLAIN MERGE INTO E3 USING VALUES (1) s (x) ON E3.n = s.x WHEN NOT MATCHED THEN INSERT (n) VALUES "
                + "(s.x)");
    }

    @Test
    public void aMergeOfValuesAndTables() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|W1.N = 1|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO W1 USING (VALUES (1)) s (x) ON W1.n = s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows updated|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|W1.N = 1|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO W1 USING (VALUES (1)) s (x) ON W1.n = s.x WHEN MATCHED THEN UPDATE SET v = 'q'");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (E1.N = S.X)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[2]|JoinFilter|null|null|joinKey: (E1.N "
            + "= S.X)|null|null|null ;; 1|5|[4]|ValuesClause|null|null|(1), (2)|null|null|null",
            "EXPLAIN MERGE INTO E1 USING (VALUES (1), (2)) s (x) ON E1.n = s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|ValuesClause|null|null|()|null|null|null "
            + ";; 1|4|[2]|Filter|null|null|(E1.N) = 1|null|null|null ;; "
            + "1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO E1 USING (VALUES ('1')) s (x) ON E1.n = s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of "
            + "rows inserted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|AntiJoin|null|null|joinKey: (E1.N = S.X)|null|null|null ;; "
            + "1|3|[2]|Aggregate|null|null|groupKeys: [E1.N]|null|null|null ;; "
            + "1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|5|[2]|ValuesClause|null|null|(1), "
            + "(2)|null|null|null",
            "EXPLAIN MERGE INTO E1 USING (VALUES (1), (2)) s (x) ON E1.n = s.x WHEN NOT MATCHED THEN INSERT (n) "
                + "VALUES (s.x)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (T.N = S.N)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|T|N|1|1|1024 ;; 1|4|[2]|JoinFilter|null|null|joinKey: (T.N = "
            + "S.N)|null|null|null ;; 1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E2|S|N|1|1|1024",
            "EXPLAIN MERGE INTO E1 t USING E2 s ON t.n = s.n WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E2|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (E3.N = E2.N)|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N IS "
            + "NOT NULL|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024 ;; "
            + "1|5|[2]|JoinFilter|null|null|joinKey: (E3.N = E2.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN MERGE INTO E2 USING E3 ON E2.n = E3.n WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows updated|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[2]|JoinFilter|null|null|joinKey: (E1.N "
            + "= W1.N)|null|null|null ;; 1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO W1 USING E1 ON W1.n = E1.n WHEN MATCHED THEN UPDATE SET v = 'q'");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows inserted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|AntiJoin|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|5|[4]|JoinFilter|null|null|joinKey: (E1.N "
            + "= W1.N)|null|null|null ;; 1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO W1 USING E1 ON W1.n = E1.n WHEN NOT MATCHED THEN INSERT (n) VALUES (E1.n)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; 1|0|null|Result|null|null|number of "
            + "rows inserted, number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|LeftOuterJoin|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[2]|Filter|null|null|W1.N IS NOT "
            + "NULL|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO W1 USING E1 ON W1.n = E1.n WHEN MATCHED THEN DELETE WHEN NOT MATCHED THEN INSERT "
                + "(n) VALUES (E1.n)");
    }

    @Test
    public void severalExistsBesideEachOther() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "2|0|null|Result|null|null|E1.N|null|null|null ;; 2|1|[0]|Filter|null|null|(RowCount(ConstantSubquery0) "
            + "> 0) AND (RowCount(ConstantSubquery0) > 0) AND (Subquery(Step1) > 0)|null|null|null ;; "
            + "2|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2) AND EXISTS (SELECT 1 FROM E3) AND EXISTS "
                + "(SELECT 1 FROM W1)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "2|0|null|Result|null|null|null|null|null|null ;; 2|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "3|0|null|Result|null|null|E1.N|null|null|null ;; 3|1|[0]|Filter|null|null|(Subquery(Step1) > 0) AND "
            + "(Subquery(Step2) = 0)|null|null|null ;; 3|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2) AND NOT EXISTS (SELECT 1 FROM E3)");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|1|null|null|null ;; "
            + "2|0|null|Result|null|null|null|null|null|null ;; 2|1|[0]|Generator|null|null|0|null|null|null ;; "
            + "3|0|null|Result|null|null|E1.N|null|null|null ;; 3|1|[0]|Filter|null|null|(Subquery(Step1) > 0) AND "
            + "(Subquery(Step2) > 0)|null|null|null ;; 3|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 WHERE EXISTS (SELECT 1 FROM E2) AND EXISTS (SELECT 1 FROM E0)");
    }

    @Test
    public void setOperationsOverOperandsThatReadNoRow() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT n FROM E1 WHERE 1 = 2 UNION SELECT n FROM E2 WHERE 1 = 2");
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT n FROM E1 WHERE 1 = 2 INTERSECT SELECT n FROM E2");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Aggregate|null|null|groupKeys: "
            + "[E1.N]|null|null|null ;; 1|2|[1]|Aggregate|null|null|groupKeys: [E1.N]|null|null|null ;; "
            + "1|3|[2]|AntiJoin|null|null|joinKey: (E2.N = E1.N)|null|null|null ;; "
            + "1|4|[3]|Aggregate|null|null|groupKeys: [E2.N]|null|null|null ;; "
            + "1|5|[4]|Generator|null|null|0|null|null|null ;; 1|6|[3]|Aggregate|null|null|groupKeys: "
            + "[E1.N]|null|null|null ;; 1|7|[6]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM E1 EXCEPT SELECT n FROM E2 WHERE 1 = 2");
    }

    @Test
    public void conditionsNoRowOrEveryRowSatisfies() {
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|null|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT n FROM E3 WHERE n = 1");
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|Generator|null|null|0|null|null|null",
            "EXPLAIN DELETE FROM E1 WHERE n > 5");
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; 1|0|null|Result|null|null|number of "
            + "rows updated, number of multi-joined rows updated|null|null|null ;; "
            + "1|1|[0]|Update|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|Generator|null|null|0|null|null|null",
            "EXPLAIN UPDATE W1 SET v = 'q' WHERE n > 5");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|0|0 ;; 1|0|null|Result|null|null|number of "
            + "rows deleted|null|null|null ;; 1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|null|1|0|0",
            "EXPLAIN DELETE FROM E1 WHERE TRUE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; "
            + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN WITH c AS (SELECT n FROM E1) SELECT n FROM c WHERE n > 0");
        assertAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|A.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (A.N = "
            + "B.N)|null|null|null ;; 1|2|[1]|Filter|null|null|A.N > 1|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|A|N|1|1|1024 ;; 1|4|[1]|Filter|null|null|B.N > "
            + "1|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (A.N = B.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|B|N|1|1|1024",
            "EXPLAIN SELECT a.n FROM E1 a JOIN E2 b ON a.n = b.n WHERE b.n > 1");
        assertAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|A.N|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT a.n FROM E1 a JOIN E2 b ON a.n = b.n WHERE b.n > 5");
    }

    @Test
    public void aConditionStandsBelowTheJoin() {
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Filter|null|null|E2.N > 0|null|null|null ;; "
            + "1|2|[1]|LeftOuterJoin|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[2]|Filter|null|null|E2.N IS NOT "
            + "NULL|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1 LEFT JOIN e2 ON e1.n = e2.n WHERE e2.n > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E3.N = "
            + "E1.N)|null|null|null ;; 1|2|[1]|Filter|null|null|E3.N > 0|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024 ;; 1|4|[1]|JoinFilter|null|null|joinKey: (E3.N "
            + "= E1.N)|null|null|null ;; 1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1 JOIN e3 ON e1.n = e3.n WHERE e3.n > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E1.N = "
            + "E2.N)|null|null|null ;; 1|2|[1]|Filter|null|null|E1.N > 1|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[1]|Filter|null|null|(E2.N < 3) AND "
            + "(E2.N > 1)|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1, e2 WHERE e1.n = e2.n AND e1.n > 1 AND e2.n < 3");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT e1.n FROM e1, e2 WHERE e1.n = e2.n AND e2.n > 2");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|CartesianJoin|null|null|null|null|null|null ;; "
            + "1|2|[1]|Filter|null|null|E1.N > 1|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[1]|Filter|null|null|E2.N > "
            + "2|null|null|null ;; 1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1, e2 WHERE e1.n > 1 AND e2.n > 2");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|3|3|3072 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E1.N = "
            + "E2.N)|null|null|null ;; 1|2|[1]|InnerJoin|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|3|[2]|Filter|null|null|E1.N > 1|null|null|null ;; "
            + "1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|5|[2]|Filter|null|null|W1.N > "
            + "1|null|null|null ;; 1|6|[5]|JoinFilter|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|7|[6]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024 ;; 1|8|[1]|Filter|null|null|E2.N > "
            + "1|null|null|null ;; 1|9|[8]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|10|[9]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1, e2, w1 WHERE e1.n = e2.n AND e2.n = w1.n AND w1.n > 1");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E1.N = "
            + "W1.N)|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; "
            + "1|3|[1]|Filter|null|null|(W1.V = 'a') AND ((W1.N + 1) > 2)|null|null|null ;; "
            + "1|4|[3]|JoinFilter|null|null|joinKey: (E1.N = W1.N)|null|null|null ;; "
            + "1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N, V|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1 JOIN w1 ON e1.n = w1.n WHERE w1.v = 'a' AND w1.n + 1 > 2");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E1.N = "
            + "E2.N)|null|null|null ;; 1|2|[1]|Filter|null|null|E1.N > 1|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[1]|Filter|null|null|E2.N > "
            + "1|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1 JOIN (SELECT n FROM e2) d ON e1.n = d.n WHERE d.n > 1");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|InnerJoin|null|null|joinKey: (E1.N = "
            + "E2.N)|null|null|null ;; 1|2|[1]|Filter|null|null|E1.N = 1|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|4|[1]|Filter|null|null|E2.N = "
            + "1|null|null|null ;; 1|5|[4]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT e1.n FROM e1 JOIN e2 ON e1.n = e2.n WHERE e2.n = 1");
    }

    @Test
    public void aConditionIsProvedOverOneRelation() {
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|COUNT(*)|null|null|null ;; 1|1|[0]|Aggregate|null|null|aggExprs: "
            + "[COUNT(*)]|null|null|null ;; 1|2|[1]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT COUNT(*) FROM e3 WHERE n = 1");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Filter|null|null|(E1.N > 5) OR (E1.N = "
            + "1)|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM e1 WHERE n > 5 OR n = 1");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Filter|null|null|E1.N > 0|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT m FROM (SELECT n AS m FROM e1) WHERE m > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|E1.N "
            + "+ 0|null|null|null ;; 1|1|[0]|Filter|null|null|(E1.N + 0) > 0|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM (SELECT n + 0 AS n FROM e1) WHERE n > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; "
            + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM (SELECT * FROM e1) d WHERE d.n > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Filter|null|null|E1.N > 0|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024",
            "EXPLAIN WITH c (m) AS (SELECT n FROM e1) SELECT m FROM c WHERE m > 0");
    }

    @Test
    public void aWriteLeavesOutWhatEveryRowSatisfies() {
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; 1|2|[1]|Filter|null|null|E3.N > "
            + "0|null|null|null ;; 1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024",
            "EXPLAIN DELETE FROM e3 WHERE n > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|0|0 ;; 1|0|null|Result|null|null|number "
            + "of rows deleted|null|null|null ;; 1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E1|X|null|1|0|0",
            "EXPLAIN DELETE FROM e1 x WHERE x.n > 0 AND x.n < 9");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; 1|2|[1]|InnerJoin|null|null|joinKey: "
            + "(E1.N = E2.N)|null|null|null ;; 1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; "
            + "1|4|[2]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN DELETE FROM e1 USING e2 WHERE e1.n = e2.n AND e1.n < 9");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; 1|2|[1]|InnerJoin|null|null|joinKey: "
            + "(E1.N = E2.N)|null|null|null ;; 1|3|[2]|Filter|null|null|E1.N > 1|null|null|null ;; "
            + "1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|5|[2]|Filter|null|null|E2.N > "
            + "1|null|null|null ;; 1|6|[5]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|7|[6]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN DELETE FROM e1 USING e2 WHERE e1.n = e2.n AND e2.n > 1");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; 1|0|null|Result|null|null|number "
            + "of rows deleted|null|null|null ;; 1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|Generator|null|null|0|null|null|null",
            "EXPLAIN DELETE FROM e1 USING e2 WHERE e1.n = e2.n AND e2.n > 2");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|number of rows updated, number of multi-joined rows updated|null|null|null ;; "
            + "1|1|[0]|Update|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|V|1|1|1024",
            "EXPLAIN UPDATE w1 SET v = v || 'q' WHERE n > 0");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows updated, number of multi-joined rows updated|null|null|null ;; "
            + "1|1|[0]|Update|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; 1|2|[1]|InnerJoin|null|null|joinKey: "
            + "(W1.N = E2.N)|null|null|null ;; 1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N|1|1|1024 ;; "
            + "1|4|[2]|JoinFilter|null|null|joinKey: (W1.N = E2.N)|null|null|null ;; "
            + "1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN UPDATE w1 SET v = 'q' FROM e2 WHERE w1.n = e2.n AND w1.n < 9");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; 1|0|null|Result|null|null|number "
            + "of rows deleted|null|null|null ;; 1|1|[0]|Delete|TEST_DB.TEST_SCHEMA.E0|null|null|null|null|null ;; "
            + "1|2|[1]|Filter|null|null|E0.N > 0|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E0|null|N|0|0|0",
            "EXPLAIN DELETE FROM e0 WHERE n > 0");
    }

    @Test
    public void aSetOperationOfFewerOperands() {
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|UNION_ALL(E2.N, E3.N)|null|null|null ;; "
            + "1|1|[0]|Filter|null|null|UNION_ALL(E2.N, E3.N) > 1|null|null|null ;; "
            + "1|2|[1]|Aggregate|null|null|groupKeys: [UNION_ALL(E2.N, E3.N)]|null|null|null ;; "
            + "1|3|[2]|UnionAll|null|null|null|null|null|null ;; "
            + "1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024 ;; "
            + "1|5|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM (SELECT n FROM e1 WHERE 1 = 2 UNION SELECT n FROM e2 UNION SELECT n FROM e3) "
                + "WHERE n > 1");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E2.N|null|null|null ;; 1|1|[0]|Aggregate|null|null|groupKeys: "
            + "[E2.N]|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT x FROM (SELECT n AS x FROM e1 WHERE 1 = 2 UNION SELECT n FROM e2)");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|0|0|0 ;; "
            + "1|0|null|Result|null|null|E2.N|null|null|null ;; 1|1|[0]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT n FROM e2 INTERSECT SELECT n FROM e1 WHERE 1 = 2");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|E1.N|null|null|null ;; 1|1|[0]|Aggregate|null|null|groupKeys: "
            + "[E1.N]|null|null|null ;; 1|2|[1]|Aggregate|null|null|groupKeys: [E1.N]|null|null|null ;; "
            + "1|3|[2]|AntiJoin|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|4|[3]|Aggregate|null|null|groupKeys: [E1.N]|null|null|null ;; "
            + "1|5|[4]|Generator|null|null|0|null|null|null ;; 1|6|[3]|Aggregate|null|null|groupKeys: "
            + "[E2.N]|null|null|null ;; 1|7|[6]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|8|[7]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN SELECT n FROM e1 WHERE 1 = 2 EXCEPT SELECT n FROM e2");
    }

    @Test
    public void aMergeOfOtherSourcesAndTargets() {
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|1 = T.N|null|null|null "
            + ";; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E1|T|N|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO e1 t USING VALUES (1) s (x) ON s.x = t.n WHEN MATCHED THEN DELETE");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|0|0 ;; 1|0|null|Result|null|null|number "
            + "of rows updated|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|W1.N = "
            + "-1|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|N, V|1|0|0 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO w1 USING VALUES (-1) s (x) ON w1.n = s.x WHEN MATCHED THEN UPDATE SET v = v || "
                + "'q'");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|W1.V = "
            + "'a'|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|V|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO w1 USING VALUES ('a') s (x) ON w1.v = s.x WHEN MATCHED THEN DELETE");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.W1|null|null|null|null|null ;; "
            + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|W1.V = "
            + "'b'|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.W1|null|V|1|1|1024 ;; "
            + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO w1 USING VALUES (1, 'b') s (a, c) ON w1.v = s.c WHEN MATCHED THEN DELETE");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E2|null|null|null|null|null ;; 1|2|[1]|InnerJoin|null|null|joinKey: "
            + "(E1.N = E2.N)|null|null|null ;; 1|3|[2]|Filter|null|null|E1.N > 1|null|null|null ;; "
            + "1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; 1|5|[2]|JoinFilter|null|null|joinKey: (E1.N "
            + "= E2.N)|null|null|null ;; 1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN MERGE INTO e2 USING (SELECT n AS m FROM e1 WHERE n > 1) s ON e2.n = s.m WHEN MATCHED THEN "
                + "DELETE");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; 1|2|[1]|InnerJoin|null|null|joinKey: "
            + "(E1.N = E2.N)|null|null|null ;; 1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|N|1|1|1024 ;; "
            + "1|4|[2]|JoinFilter|null|null|joinKey: (E1.N = E2.N)|null|null|null ;; "
            + "1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.E2|null|N|1|1|1024",
            "EXPLAIN MERGE INTO e1 USING e2 ON e1.n = e2.n WHEN MATCHED AND e2.n > 1 THEN DELETE");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E1|null|null|null|null|null ;; "
            + "1|2|[1]|InnerJoin|null|null|null|null|null|null ;; "
            + "1|3|[2]|TableScan|TEST_DB.TEST_SCHEMA.E1|null|null|1|1|1024 ;; "
            + "1|4|[2]|JoinFilter|null|null|null|null|null|null ;; "
            + "1|5|[4]|TableScan|TEST_DB.TEST_SCHEMA.W1|S|null|1|1|1024",
            "EXPLAIN MERGE INTO e1 USING w1 s ON e1.n = s.n AND s.v = 'a' WHEN MATCHED THEN DELETE");
        assertEngineAnswer("null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
            + "1|0|null|Result|null|null|number of rows inserted, number of rows deleted|null|null|null ;; "
            + "1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.E3|null|null|null|null|null ;; "
            + "1|2|[1]|LeftOuterJoin|null|null|joinKey: (E3.N = S.N)|null|null|null ;; 1|3|[2]|Filter|null|null|E3.N "
            + "IS NOT NULL|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.E3|null|N|1|1|1024 ;; "
            + "1|5|[2]|TableScan|TEST_DB.TEST_SCHEMA.W1|S|N, V|1|1|1024",
            "EXPLAIN MERGE INTO e3 USING w1 s ON e3.n = s.n WHEN MATCHED THEN DELETE WHEN NOT MATCHED THEN "
                + "INSERT (n) VALUES (LENGTH(s.v))");
    }

    /** A HAVING still reads the table, filtered by the condition no row of it satisfies. */
    @Test
    public void aFilterNoRowPassesStandsUnderAHaving() {
        for (final String written : new String[] {"SELECT n FROM e1 WHERE n > 5 GROUP BY n HAVING COUNT(*) > 0",
            "SELECT e1.n FROM e1 JOIN e2 ON e1.n = e2.n WHERE e2.n > 2 GROUP BY e1.n HAVING COUNT(*) > 0"}) {
            final String plan = String.valueOf(engine.executeQuery("EXPLAIN USING TEXT " + written).getRows().get(0)
                .getValue(0));
            assertTrue(plan.contains("E1.N > 5") || plan.contains("E2.N > 2"), plan);
            assertTrue(plan.contains("TableScan"), plan);
        }
    }

    /** A permanent target and a temporary one are planned alike. */
    @Test
    public void aPermanentAndATemporaryTarget() {
        engine.execute("CREATE TABLE p1 (n INT, v VARCHAR)");
        engine.execute("INSERT INTO p1 VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "deleted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.P1|null|null|null|null|null ;; "
                + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|P1.N = "
                + "1|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.P1|null|N|1|1|1024 ;; "
                + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO P1 USING (VALUES (1)) s (x) ON P1.n = s.x WHEN MATCHED THEN DELETE");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "updated|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.P1|null|null|null|null|null ;; "
                + "1|2|[1]|CartesianJoin|null|null|null|null|null|null ;; 1|3|[2]|Filter|null|null|P1.N = "
                + "1|null|null|null ;; 1|4|[3]|TableScan|TEST_DB.TEST_SCHEMA.P1|null|N|1|1|1024 ;; "
                + "1|5|[2]|ValuesClause|null|null|()|null|null|null",
            "EXPLAIN MERGE INTO P1 USING (VALUES (1, 'k')) s (a, c) ON P1.n = s.a WHEN MATCHED THEN UPDATE SET v = "
                + "s.c");
        assertAnswer("null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Merge|TEST_DB.TEST_SCHEMA.P1|null|null|null|null|null ;; "
                + "1|2|[1]|AntiJoin|null|null|joinKey: (S.X = P1.N)|null|null|null ;; "
                + "1|3|[2]|ValuesClause|null|null|(1)|null|null|null ;; "
                + "1|5|[4]|JoinFilter|null|null|joinKey: (S.X = P1.N)|null|null|null ;; "
                + "1|6|[5]|TableScan|TEST_DB.TEST_SCHEMA.P1|null|N|1|1|1024",
            "EXPLAIN MERGE INTO P1 USING (VALUES (1)) s (x) ON P1.n = s.x WHEN NOT MATCHED THEN INSERT (n) VALUES "
                + "(s.x)");
        for (final String merged : new String[] {
            "USING (VALUES (1)) s (x) ON %1$s.n = s.x WHEN MATCHED THEN DELETE",
            "USING (VALUES (1)) s (x) ON %1$s.n = s.x WHEN MATCHED THEN UPDATE SET v = 'q'",
            "USING (VALUES (1, 'k')) s (a, c) ON %1$s.n = s.a WHEN MATCHED THEN UPDATE SET v = s.c",
            "USING (VALUES ('1')) s (x) ON %1$s.n = s.x WHEN MATCHED THEN DELETE",
            "USING (VALUES (1)) s (x) ON %1$s.n = s.x WHEN NOT MATCHED THEN INSERT (n) VALUES (s.x)",
            "USING E1 ON %1$s.n = E1.n WHEN MATCHED THEN UPDATE SET v = 'q'",
            "USING E1 ON %1$s.n = E1.n WHEN NOT MATCHED THEN INSERT (n) VALUES (E1.n)",
            "USING E1 ON %1$s.n = E1.n WHEN MATCHED THEN DELETE WHEN NOT MATCHED THEN INSERT (n) VALUES (E1.n)"}) {
            final String temporary = answer("EXPLAIN MERGE INTO W1 " + String.format(merged, "W1"));
            assertEquals(temporary.replace("W1", "P1"),
                answer("EXPLAIN MERGE INTO P1 " + String.format(merged, "P1")), merged);
        }
    }

    /** A masking policy hides what its column holds: no condition over it is proved. */
    @Test
    public void aMaskedColumnProvesNothing() {
        engine.execute("CREATE MASKING POLICY hidden AS (v INT) RETURNS INT -> 0");
        engine.execute("ALTER TABLE e2 MODIFY COLUMN n SET MASKING POLICY hidden");
        for (final String written : new String[] {"SELECT e1.n FROM e1 JOIN e2 ON e1.n = e2.n WHERE e2.n > 0",
            "SELECT n FROM (SELECT n FROM e2) WHERE n > 0"}) {
            assertTrue(String.valueOf(engine.executeQuery("EXPLAIN USING TEXT " + written).getRows().get(0)
                .getValue(0)).contains("E2.N > 0"), written);
        }
    }
}
