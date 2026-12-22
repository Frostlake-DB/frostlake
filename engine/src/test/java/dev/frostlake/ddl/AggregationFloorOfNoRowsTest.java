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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A floor of no rows and a floor of one row both ask for aggregation: neither hands out a row of the table, to a
 * query or to a statement that writes elsewhere. They differ over the groups no row of the table falls into, which
 * an outer join or a UNION ALL makes of another relation's rows: a floor of none shows them, a floor of one folds
 * them.
 */
public class AggregationFloorOfNoRowsTest extends AggregationPolicyCases {

    @BeforeEach
    public void floors() {
        engine.execute("CREATE AGGREGATION POLICY ap_0 AS () RETURNS AGGREGATION_CONSTRAINT"
            + " -> AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 0)");
        engine.execute("CREATE AGGREGATION POLICY ap_1 AS () RETURNS AGGREGATION_CONSTRAINT"
            + " -> AGGREGATION_CONSTRAINT(MIN_GROUP_SIZE => 1)");
        engine.execute("CREATE TABLE g0 (dept VARCHAR, sal NUMBER) WITH AGGREGATION POLICY ap_0");
        engine.execute("CREATE TABLE g1 (dept VARCHAR, sal NUMBER) WITH AGGREGATION POLICY ap_1");
        engine.execute("INSERT INTO g0 VALUES ('a', 1), ('b', 2)");
        engine.execute("INSERT INTO g1 VALUES ('a', 1), ('b', 2)");
    }

    @Test
    public void aGroupOfAnotherRelationsRowsAloneIsShownUnderAFloorOfNone() {
        assertRows("[a,1] [b,2] [d,1]",
            "SELECT o.dept, COUNT(*) FROM open_t o LEFT JOIN g0 ON o.dept = g0.dept GROUP BY o.dept ORDER BY 1");
        assertRows("[a,1] [b,2] [d,1]",
            "SELECT o.dept, COUNT(*) FROM g0 RIGHT JOIN open_t o ON o.dept = g0.dept GROUP BY o.dept ORDER BY 1");
        assertRows("[a] [b] [d]", "SELECT DISTINCT o.dept FROM open_t o LEFT JOIN g0 ON o.dept = g0.dept ORDER BY 1");
        assertRows("[a,2] [b,3] [d,1]", "SELECT dept, COUNT(*) FROM (SELECT dept FROM g0 UNION ALL"
            + " SELECT dept FROM open_t) GROUP BY dept ORDER BY 1");
        assertRows("[0]", "SELECT COUNT(*) FROM open_t o JOIN g0 ON o.dept = g0.dept WHERE 1 = 0");
    }

    @Test
    public void aGroupOfAnotherRelationsRowsAloneIsFoldedUnderAFloorOfOne() {
        assertRows("[a,1] [b,2] [null,null]",
            "SELECT o.dept, COUNT(*) FROM open_t o LEFT JOIN g1 ON o.dept = g1.dept GROUP BY o.dept ORDER BY 1");
        assertRows("[a,1] [b,2] [null,null]",
            "SELECT o.dept, COUNT(*) FROM g1 FULL JOIN open_t o ON o.dept = g1.dept GROUP BY o.dept ORDER BY 1");
        assertRows("[a] [b] [null]",
            "SELECT DISTINCT o.dept FROM open_t o LEFT JOIN g1 ON o.dept = g1.dept ORDER BY 1");
        assertRows("[a,2] [b,3] [null,null]", "SELECT dept, COUNT(*) FROM (SELECT dept FROM g1 UNION ALL"
            + " SELECT dept FROM open_t) GROUP BY dept ORDER BY 1");
        assertRows("[null]", "SELECT COUNT(*) FROM open_t o JOIN g1 ON o.dept = g1.dept WHERE 1 = 0");
    }

    @Test
    public void aFloorOfNoneStillHandsOutNoRow() {
        for (final String read : new String[] {"SELECT dept FROM g0", "SELECT * FROM (SELECT * FROM g0)",
            "WITH c AS (SELECT * FROM g0) SELECT * FROM c", "SELECT * FROM g0 LIMIT 1",
            "SELECT o.dept FROM open_t o JOIN g0 ON o.dept = g0.dept",
            "SELECT dept, sal FROM g0 UNION ALL SELECT dept, 0 FROM open_t"}) {
            assertRefused(REQUIRED, read);
        }
        assertRefused(SUBQUERY_REQUIRED, "SELECT (SELECT sal FROM g0 WHERE dept = 'a')");
        assertRefused(SUBQUERY_REQUIRED, "SELECT title FROM open_t WHERE dept IN (SELECT dept FROM g0)");
        assertRefused(unsupported("window functions"), "SELECT sal, ROW_NUMBER() OVER (ORDER BY sal) FROM g0");
        assertRefused(unsupported("PIVOT"), "SELECT * FROM g0 PIVOT (SUM(sal) FOR dept IN ('a', 'b'))");
        engine.execute("CREATE VIEW v0 AS SELECT * FROM g0");
        assertRefused(REQUIRED, "SELECT * FROM v0");
        assertRows("[2]", "SELECT COUNT(*) FROM v0");
    }

    @Test
    public void aFloorOfNoneStillTellsNoValueOfARow() {
        assertLeaks("MIN(SAL)", "SELECT dept, MIN(sal) FROM g0 GROUP BY dept");
        assertLeaks("(MAX(G0.SAL)) > 1", "SELECT dept, COUNT(*) FROM g0 GROUP BY dept HAVING MAX(sal) > 1");
        assertLeaks("MAX(G0.SAL) ASC NULLS LAST", "SELECT dept, COUNT(*) FROM g0 GROUP BY dept ORDER BY MAX(sal)");
        assertRows("[a,1] [b,2]", "SELECT dept, SUM(sal) FROM g0 GROUP BY dept HAVING COUNT(*) > 0 ORDER BY SUM(sal)");
    }

    @Test
    public void aFloorOfNoneStillWritesNoRowElsewhere() {
        assertRefused(REQUIRED, "CREATE TABLE made AS SELECT * FROM g0");
        assertRefused(REQUIRED, "INSERT INTO t2 SELECT dept, sal FROM g0");
        assertRefused(unsupported("UNION"), "UPDATE t2 SET n = g0.sal FROM g0 WHERE g0.dept = t2.dept");
        assertRefused(unsupported("UNION"), "DELETE FROM t2 USING g0 WHERE g0.dept = t2.dept");
        assertRefused(REQUIRED,
            "MERGE INTO t2 USING g0 ON t2.dept = g0.dept WHEN MATCHED THEN UPDATE SET n = g0.sal");
        assertRefused(REQUIRED, "MERGE INTO t2 USING (SELECT dept, sal FROM g0) s ON t2.dept = s.dept"
            + " WHEN NOT MATCHED THEN INSERT VALUES (s.dept, s.sal)");
        assertRows("[a,1] [b,2]", "SELECT dept, n FROM t2 ORDER BY 1");
        engine.execute("INSERT INTO t2 SELECT dept, SUM(sal) FROM g0 GROUP BY dept");
        assertRows("[a,1] [a,1] [b,2] [b,2]", "SELECT dept, n FROM t2 ORDER BY 1");
    }
}
