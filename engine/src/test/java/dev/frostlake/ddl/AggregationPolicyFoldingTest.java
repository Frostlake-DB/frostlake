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
package dev.frostlake.ddl;

import org.junit.jupiter.api.Test;

/**
 * What a query over a relation under an aggregation policy answers for the groups below the floor: every aggregate
 * of theirs reads NULL, and they answer one row together.
 */
public class AggregationPolicyFoldingTest extends AggregationPolicyCases {

    /** An empty group is one of too few rows, unless the policy asks for none. */
    @Test
    public void anAggregateOfTooFewRowsReadsNull() {
        assertRows("[null,null]", "SELECT SUM(sal), COUNT(*) FROM g WHERE dept = 'z'");
        assertRows("", "SELECT dept, COUNT(*) FROM g WHERE dept = 'z' GROUP BY dept");
        assertRows("[0]", "SELECT COALESCE(COUNT(*), 0) FROM g WHERE dept = 'z'");
        assertRows("[null]", "SELECT COUNT(*) FROM (SELECT * FROM g) WHERE dept = 'z'");
        assertRows("[null]", "SELECT COUNT(*) FROM g WHERE dept = 'z' HAVING COUNT(*) IS NULL");
        assertRows("", "SELECT COUNT(*) FROM g WHERE dept = 'z' HAVING COUNT(*) = 0");
        assertRows("[7,null]", "SELECT 7, COUNT(*) FROM g WHERE dept = 'b'");
        assertRows("[7]", "SELECT 7 FROM g WHERE dept = 'b' HAVING COUNT(*) IS NULL");
        assertRows("[1]", "SELECT NVL(COUNT(*), 0) + 1 FROM g WHERE dept = 'z'");
        assertRows("[null]", "SELECT COUNT(*) FROM g WHERE MOD(HASH(eid), 1000000007) = 3");
        assertRows("[null]", "SELECT COUNT(*) FROM (SELECT dept FROM g LIMIT 0)");
        assertRows("[5]", "SELECT COUNT(*) FROM (SELECT dept FROM g LIMIT 5)");
    }

    @Test
    public void theRemainderIsOneGroup() {
        assertRows("[A,a4] [null,null]", "SELECT UPPER(dept), dept || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("", "SELECT COUNT(*) FROM g GROUP BY dept HAVING dept = 'b'");
        assertRows("[null,360]", "SELECT eid, SUM(sal) FROM g GROUP BY GROUPING SETS ((eid))");
        assertRows("[0,4] [0,4]", "SELECT GROUPING(dept), COUNT(*) FROM g GROUP BY dept");
        assertRows("[2]", "SELECT COUNT(*) FROM (SELECT dept FROM g GROUP BY dept)");
        assertRows("[2]", "SELECT COUNT(*) FROM (SELECT DISTINCT dept FROM g)");
        assertRows("[null,1]",
            "SELECT dept, COUNT(*) FROM (SELECT dept, sal, COUNT(*) c FROM g GROUP BY"
                + " dept, sal) GROUP BY dept ORDER BY 1");
        assertRows("[4]", "SELECT MAX(c) FROM (SELECT dept, COUNT(*) c FROM g GROUP BY dept)");
        assertRows("[a,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept <> 'b' ORDER BY 1");
        assertRows("", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept <> 'a' ORDER BY 1");
        assertRows("", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING UPPER(dept) = 'B' ORDER BY 1");
        assertRows("[null,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING UPPER(dept) IS NULL ORDER BY 1");
        assertRows("", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept IN ('b', 'c') ORDER BY 1");
        assertRows("[a,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept IN ('a', 'c') ORDER BY 1");
        assertRows("[a,4] [null,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING COUNT(*) = 4 ORDER BY 1");
        assertRows("", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING COUNT(*) = 2 ORDER BY 1");
        assertRows("[null,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING SUM(sal) > 200 ORDER BY 1");
        assertRows("[a,4] [null,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING TRUE ORDER BY 1");
        assertRows("[a,7,4] [null,7,4]", "SELECT dept, 7, COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a,4] [null,4]", "SELECT dept, COUNT(*) c FROM g GROUP BY dept HAVING c > 1 ORDER BY 1");
        assertRows("[a,4]",
            "SELECT dept, COUNT(*) c FROM g GROUP BY dept HAVING c > 1 AND dept = 'a'"
                + " ORDER BY 1");
        assertRows("[a4]", "SELECT dept || COUNT(*) x FROM g GROUP BY dept HAVING x = 'a4'");
        assertRows("[a,4] [null,4]", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING COUNT(*) > (SELECT 1)");
        assertRows("[a,4] [null,4]",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING COUNT(*) BETWEEN 1 AND"
                + " 10 ORDER BY 1");
    }

    @Test
    public void theRemainderJoinsAGroupOfNullKeys() {
        assertRows("[null,6]", "SELECT dept, COUNT(*) FROM nu GROUP BY dept ORDER BY 2");
        assertRows("[null,6,21]",
            "SELECT dept, COUNT(*), SUM(sal) FROM nu GROUP BY dept HAVING dept IS NULL"
                + " ORDER BY 3");
        assertRows("",
            "SELECT dept, COUNT(*), SUM(sal) FROM nu GROUP BY dept HAVING dept IS NOT"
                + " NULL ORDER BY 3");
        assertRows("[null,6,21]",
            "SELECT dept, COUNT(*), SUM(sal) FROM nu GROUP BY dept HAVING NVL(dept,"
                + " 'q') = 'q' ORDER BY 3");
        assertRows("[q,21]", "SELECT NVL(dept, 'q'), SUM(sal) FROM nu GROUP BY dept ORDER BY 2");
        assertRows("[null,21]",
            "SELECT * FROM (SELECT dept, SUM(sal) c FROM nu GROUP BY dept) WHERE dept"
                + " IS NULL ORDER BY 2");
        assertRows("[null]", "SELECT DISTINCT dept FROM nu");
    }

    @Test
    public void aWindowOverGroupsReadsTheRemainder() {
        assertRows("[a,4,1] [null,4,1]",
            "SELECT dept, COUNT(*), RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY"
                + " dept ORDER BY 1");
        assertRows("[a,4,1] [null,4,2]",
            "SELECT dept, c, ROW_NUMBER() OVER (ORDER BY c, dept) FROM (SELECT dept,"
                + " COUNT(*) c FROM g GROUP BY dept) ORDER BY 1");
        assertRows("[a,4]",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept QUALIFY ROW_NUMBER() OVER"
                + " (ORDER BY COUNT(*)) = 1");
        assertRows("[360] [360]", "SELECT SUM(SUM(sal)) OVER () FROM g GROUP BY dept");
        assertRows("[a,4] [null,4]",
            "SELECT dept, SUM(COUNT(*)) OVER (PARTITION BY dept) FROM g GROUP BY dept"
                + " ORDER BY 1");
        assertRows("[a,1] [null,1]",
            "SELECT dept, RANK() OVER (PARTITION BY LENGTH(dept) ORDER BY COUNT(*)) r"
                + " FROM g GROUP BY dept ORDER BY 1");
        assertRows("[5] [5]",
            "SELECT COUNT(*) + RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept"
                + " ORDER BY 1");
        assertRows("[4] [4]", "SELECT MAX(COUNT(*)) OVER () FROM g GROUP BY dept");
        assertRows("[a,4]",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept QUALIFY COUNT(*) > 1 AND"
                + " RANK() OVER (ORDER BY dept) = 1");
    }

    @Test
    public void distinctFoldsItsValues() {
        assertRows("[a,100] [null,null]", "SELECT DISTINCT dept, SUM(sal) OVER (PARTITION BY dept) FROM g ORDER BY 1");
        assertRows("[8]", "SELECT DISTINCT COUNT(*) OVER () FROM g");
        assertRows("[80]", "SELECT DISTINCT MAX(sal) OVER () FROM g");
        assertRows("[a,8] [null,null]", "SELECT DISTINCT dept, COUNT(*) OVER () FROM g ORDER BY 1");
        assertRows("[null,null]", "SELECT DISTINCT SUM(sal) OVER (), COUNT(*) OVER () FROM g WHERE dept = 'b'");
        assertRows("[361]", "SELECT DISTINCT SUM(sal) OVER () + 1 FROM g");
        assertRows("[1]", "SELECT COUNT(*) FROM (SELECT DISTINCT SUM(sal) OVER () FROM g)");
        assertRows("[null]", "SELECT DISTINCT SUM(sal) OVER (ORDER BY sal) FROM g");
        assertRows("[null]", "SELECT DISTINCT LAG(sal) OVER (ORDER BY sal) FROM g");
        assertRows("[a,10] [null,null]",
            "SELECT DISTINCT dept, FIRST_VALUE(sal) OVER (PARTITION BY dept ORDER BY"
                + " sal) FROM g ORDER BY 1");
        assertRows("[2]", "SELECT DISTINCT LENGTH(dept) + 1 FROM g");
        assertRows("[a,4] [null,4]", "SELECT DISTINCT dept, COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a]", "SELECT DISTINCT dept FROM g QUALIFY COUNT(*) OVER (PARTITION BY dept) > 2");
    }

    @Test
    public void aJoinRepeatsNoRow() {
        assertRows("[a,8] [null,8]",
            "SELECT g.dept, COUNT(*) FROM g, LATERAL FLATTEN(INPUT =>"
                + " ARRAY_CONSTRUCT(1, 2)) f GROUP BY g.dept ORDER BY 1");
        assertRows("[a,4] [null,null]",
            "SELECT g.dept, COUNT(*) FROM g JOIN open_t o ON g.dept = o.dept GROUP BY"
                + " g.dept ORDER BY 1");
        assertRows("[a,16] [null,8]",
            "SELECT x.dept, COUNT(*) FROM g x JOIN g y ON x.dept = y.dept GROUP BY"
                + " x.dept ORDER BY 1");
        assertRows("[a] [null]", "SELECT DISTINCT x.dept FROM g x JOIN g y ON x.dept = y.dept ORDER BY 1");
        assertRows("[a,4] [null,null]",
            "SELECT dept, COUNT(*) FROM (SELECT g.dept FROM g JOIN open_t o ON g.dept"
                + " = o.dept) GROUP BY dept ORDER BY 1");
        assertRows("[32]", "SELECT COUNT(*) FROM open_t o, LATERAL (SELECT sal FROM g) l");
        assertRows("[8]",
            "SELECT COUNT(*) FROM g, LATERAL (SELECT title FROM open_t o WHERE g.dept"
                + " = o.dept) l");
        assertRows("[3]",
            "WITH RECURSIVE r (e) AS (SELECT 1 UNION ALL SELECT e + 1 FROM r WHERE e <"
                + " 3) SELECT COUNT(*) FROM r JOIN g ON g.eid = r.e");
    }

    @Test
    public void eachGuardedArmOfAUnionAllHoldsTheFloor() {
        assertRows("[12]", "SELECT COUNT(*) FROM (SELECT dept FROM g UNION ALL SELECT dept FROM open_t)");
        assertRows("[a,8] [null,8]",
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM g UNION ALL SELECT dept FROM"
                + " g) GROUP BY dept ORDER BY 1");
        assertRows("[null,null]",
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM g WHERE dept = 'c' UNION ALL"
                + " SELECT dept FROM open_t) GROUP BY dept ORDER BY 1");
        assertRows("[null,null]",
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM g WHERE eid IN (1,2,3) UNION"
                + " ALL SELECT dept FROM g WHERE eid = 5 UNION ALL SELECT dept FROM open_t)"
                + " GROUP BY dept ORDER BY 1");
        assertRows("[null]",
            "SELECT COUNT(*) FROM (SELECT dept FROM g WHERE dept = 'b' UNION ALL"
                + " SELECT dept FROM t2)");
        assertRows("[a] [null]",
            "SELECT DISTINCT dept FROM (SELECT dept FROM g UNION ALL SELECT dept FROM"
                + " open_t) ORDER BY 1");
        assertRows("[7]",
            "SELECT COUNT(*) FROM (SELECT dept FROM g WHERE eid <= 3 UNION ALL SELECT"
                + " dept FROM open_t)");
        assertRows("[null]",
            "SELECT COUNT(*) FROM (SELECT dept FROM g WHERE eid <= 3 UNION ALL SELECT"
                + " dept FROM g WHERE eid = 5)");
        assertRows("[null]",
            "SELECT COUNT(*) FROM (SELECT dept FROM g WHERE eid <= 2 UNION ALL SELECT"
                + " dept FROM g WHERE eid IN (5, 6))");
        assertRows("[8]",
            "SELECT COUNT(*) FROM (SELECT * FROM g WHERE eid <= 4 UNION ALL SELECT *"
                + " FROM g WHERE eid > 4)");
        assertRows("[null,8]",
            "SELECT dept, COUNT(*) FROM (SELECT * FROM g WHERE eid <= 4 UNION ALL"
                + " SELECT * FROM g WHERE eid > 4) GROUP BY dept");
        assertRows("[5]",
            "SELECT COUNT(*) FROM (SELECT DISTINCT dept FROM g UNION ALL SELECT"
                + " DISTINCT dept FROM open_t)");
        assertRows("[14]",
            "SELECT COUNT(*) FROM (SELECT dept FROM g UNION ALL SELECT dept FROM"
                + " open_t) u JOIN open_t o ON u.dept = o.dept");
        assertRows("[a,5] [null,null]",
            "SELECT d, COUNT(*) FROM (SELECT dept AS d FROM (SELECT dept, sal FROM g"
                + " WHERE eid <= 4 UNION ALL SELECT dept, 1 FROM open_t)) GROUP BY d ORDER BY 1");
        assertRows("[a,5] [null,null]",
            "SELECT u.dept, COUNT(*) FROM (SELECT dept FROM g WHERE eid <= 4 UNION ALL"
                + " SELECT dept FROM open_t) u JOIN t2 ON u.dept = t2.dept GROUP BY u.dept"
                + " ORDER BY 1");
        assertRows("[a,5] [null,7]",
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM g UNION ALL BY NAME SELECT"
                + " title, dept FROM open_t) GROUP BY dept ORDER BY 1");
        assertRows("[null,24]",
            "SELECT eid, COUNT(*) FROM (SELECT * FROM g UNION ALL SELECT * FROM g"
                + " UNION ALL SELECT * FROM g) GROUP BY eid ORDER BY 1");
    }

    @Test
    public void anotherSetOperationCountsItsResult() {
        assertRows("[null]", "SELECT COUNT(*) FROM (SELECT dept FROM g INTERSECT SELECT dept FROM open_t)");
        assertRows("[null]", "SELECT COUNT(*) FROM (SELECT dept FROM g EXCEPT SELECT dept FROM t2)");
        assertRows("[null]", "SELECT COUNT(*) FROM (SELECT dept FROM open_t EXCEPT SELECT dept FROM g)");
        assertRows("[4]",
            "SELECT COUNT(*) FROM (SELECT eid FROM g INTERSECT SELECT n FROM (SELECT"
                + " column1 n FROM VALUES (1),(2),(3),(4)))");
        assertRows("[4]",
            "SELECT COUNT(*) FROM (SELECT column1 n FROM VALUES (1),(2),(3),(4)"
                + " INTERSECT SELECT eid FROM g)");
        assertRows("[7]", "SELECT COUNT(*) FROM (SELECT eid FROM g EXCEPT SELECT 1)");
        assertRows("[3]",
            "SELECT COUNT(*) FROM (SELECT column1 n FROM VALUES (1),(2),(13),(14),(15)"
                + " EXCEPT SELECT eid FROM g)");
        assertRows("[8]", "SELECT COUNT(*) FROM (SELECT eid FROM g INTERSECT SELECT eid FROM g)");
        assertRows("[null,8]",
            "SELECT eid, COUNT(*) FROM (SELECT eid FROM g INTERSECT SELECT eid FROM g)"
                + " GROUP BY eid");
        assertRows("[4]", "SELECT COUNT(*) FROM (SELECT dept FROM g UNION BY NAME SELECT dept FROM open_t)");
        assertRows("[null,4]",
            "SELECT dept, COUNT(*) FROM ((SELECT dept FROM g UNION ALL SELECT dept"
                + " FROM open_t) EXCEPT SELECT 'zz') GROUP BY dept ORDER BY 1");
        assertRows("[null]",
            "SELECT COUNT(*) FROM (SELECT eid FROM g UNION ALL (SELECT eid FROM g"
                + " INTERSECT SELECT 1))");
        assertRows("[null]", "SELECT COUNT(*) FROM (SELECT eid FROM g WHERE eid > 6 EXCEPT SELECT 1)");
        assertRows("[null]",
            "SELECT COUNT(*) FROM (SELECT dept FROM g WHERE dept = 'b' EXCEPT SELECT"
                + " 'q' UNION ALL SELECT dept FROM open_t)");
    }

    @Test
    public void aGroupingOfOneSetFolds() {
        assertRows("[8]", "SELECT COUNT(*) FROM g GROUP BY GROUPING SETS (())");
        assertRows("[a,4,1] [a,null,1] [null,4,1] [null,null,1] [null,null,2]",
            "SELECT dept, c, COUNT(*) FROM (SELECT dept, COUNT(*) c FROM g GROUP BY"
                + " dept) GROUP BY ROLLUP (dept, c) ORDER BY 1, 2");
        assertRows("[null,null,8]", "SELECT dept, eid, COUNT(*) FROM g GROUP BY GROUPING SETS ((dept, eid))");
        assertRows("[null,null,8]", "SELECT dept, eid, COUNT(*) FROM g GROUP BY dept, GROUPING SETS ((eid))");
    }

    @Test
    public void aFloorOfNoRowsOrOneFoldsNoGroup() {
        engine.execute("CREATE AGGREGATION POLICY ap_0 AS () RETURNS AGGREGATION_CONSTRAINT"
            + " -> AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 0)");
        engine.execute("CREATE AGGREGATION POLICY ap_1 AS () RETURNS AGGREGATION_CONSTRAINT"
            + " -> AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 1)");
        engine.execute("CREATE TABLE g0 (dept VARCHAR, sal NUMBER) WITH AGGREGATION POLICY ap_0");
        engine.execute("CREATE TABLE g1 (dept VARCHAR, sal NUMBER) WITH AGGREGATION POLICY ap_1");
        engine.execute("INSERT INTO g0 VALUES ('a', 1), ('b', 2)");
        engine.execute("INSERT INTO g1 VALUES ('a', 1), ('b', 2)");
        assertRows("[a,1] [b,1]", "SELECT dept, COUNT(*) FROM g0 GROUP BY dept ORDER BY 1");
        assertRows("[0]", "SELECT COUNT(*) FROM g0 WHERE dept = 'z'");
        assertRows("[a,1] [b,1]", "SELECT dept, COUNT(*) FROM g1 GROUP BY dept ORDER BY 1");
        assertRows("[null]", "SELECT COUNT(*) FROM g1 WHERE dept = 'z'");
        assertRefused(REQUIRED, "SELECT * FROM g0");
        assertLeaks("MAX(SAL)", "SELECT MAX(sal) FROM g0");
        assertRefused(unsupported("grouping sets"), "SELECT dept, COUNT(*) FROM g0 GROUP BY ROLLUP (dept)");
        assertRefused(REQUIRED, "SELECT * FROM g1");
    }

    @Test
    public void unpivotedAndMatchedRowsAreGuardedNoMore() {
        assertRows("[a,8] [b,4] [c,4]",
            "SELECT dept, COUNT(*) FROM g UNPIVOT (v FOR n IN (sal, eid)) GROUP BY"
                + " dept ORDER BY dept");
        assertRows("[EID,8] [SAL,8]",
            "SELECT n, COUNT(*) FROM g UNPIVOT (v FOR n IN (sal, eid)) GROUP BY n ORDER BY n");
        assertRows("[a] [b] [c]", "SELECT DISTINCT dept FROM g UNPIVOT (v FOR n IN (sal, eid)) ORDER BY dept");
        assertRows("[4]", "SELECT COUNT(*) FROM g UNPIVOT (v FOR n IN (sal, eid)) WHERE dept = 'b'");
        assertRows("[1]", "SELECT COUNT(*) FROM g UNPIVOT (v FOR n IN (sal, eid)) WHERE v = 5");
        assertRows("[80]", "SELECT MAX(v) FROM g UNPIVOT (v FOR n IN (sal, eid))");
        assertRows("[8]",
            "SELECT COUNT(*) FROM g MATCH_RECOGNIZE (PARTITION BY dept ORDER BY eid"
                + " MEASURES FIRST(sal) AS s ONE ROW PER MATCH PATTERN (x) DEFINE x AS sal > 0)");
        assertRows("[b,SAL,50] [b,EID,5]",
            "SELECT * FROM (SELECT dept, sal, eid FROM g WHERE eid = 5) UNPIVOT (v FOR"
                + " n IN (sal, eid))");
        assertRows("[a,40] [b,60] [c,80]",
            "SELECT dept, MAX(v) FROM (SELECT dept, sal, eid FROM g) UNPIVOT (v FOR n"
                + " IN (sal, eid)) GROUP BY dept ORDER BY 1");
        assertRows("[80]",
            "SELECT * FROM (SELECT * FROM g) MATCH_RECOGNIZE (ORDER BY eid MEASURES"
                + " LAST(sal) AS s ONE ROW PER MATCH PATTERN (x+) DEFINE x AS sal > 0)");
    }
}
