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
 * The constructs that hand out rows of a relation under an aggregation policy, each refused in its own sentence,
 * and the statements that read it.
 */
public class AggregationPolicyRefusalTest extends AggregationPolicyCases {

    @Test
    public void aWindowOverRowsIsRefused() {
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT RATIO_TO_REPORT(sal) OVER () FROM g");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT COUNT(*) FROM (SELECT ROW_NUMBER() OVER (ORDER BY sal) r FROM g)");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT dept FROM g QUALIFY ROW_NUMBER() OVER (ORDER BY sal) = 1");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT MAX(sal) OVER () FROM g");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT dept FROM g ORDER BY ROW_NUMBER() OVER (ORDER BY sal)");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT ROW_NUMBER() OVER (ORDER BY 1) FROM (SELECT * FROM g)");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT SUM(sal) OVER () FROM g");
    }

    @Test
    public void moreThanOneGroupingSetIsRefused() {
        assertRefused(unsupported("grouping sets"),
            "SELECT COUNT(*) FROM (SELECT dept, COUNT(*) FROM g GROUP BY ROLLUP (dept))");
        assertRefused(unsupported("grouping sets"),
            "SELECT dept, COUNT(*) FROM (SELECT * FROM g) GROUP BY CUBE (dept)");
        assertRefused(unsupported("grouping sets"),
            "SELECT dept, COUNT(*) FROM g GROUP BY GROUPING SETS ((dept), (dept)) ORDER BY 1");
        assertRefused(unsupported("grouping sets"), "SELECT dept, sal, COUNT(*) FROM g GROUP BY ROLLUP (dept)");
    }

    @Test
    public void aUnionThatDropsDuplicatesIsRefused() {
        assertRefused(unsupported("UNION"), "SELECT dept FROM open_t UNION SELECT dept FROM g");
        assertRefused(unsupported("UNION"),
            "SELECT dept, COUNT(*) FROM (SELECT dept FROM g UNION SELECT dept FROM"
                + " open_t) GROUP BY dept ORDER BY 1");
        assertRefused(unsupported("UNION"), "SELECT COUNT(*) FROM (SELECT dept FROM g UNION SELECT dept FROM open_t)");
        assertRefused(unsupported("UNION"),
            "SELECT dept FROM g UNION SELECT dept FROM open_t UNION ALL SELECT dept FROM t2");
        assertRefused(unsupported("UNION"),
            "SELECT DISTINCT dept FROM (SELECT dept FROM open_t UNION SELECT dept FROM g)");
        assertRefused(unsupported("UNION"), "SELECT dept FROM g INTERSECT SELECT dept FROM g UNION SELECT 'a'");
        assertRefused(unsupported("UNION"), "SELECT eid FROM g START WITH eid = 1 CONNECT BY eid = PRIOR eid + 1");
        assertRefused(unsupported("UNION"),
            "SELECT DISTINCT dept FROM g CONNECT BY eid = PRIOR eid + 1 AND dept ="
                + " PRIOR dept ORDER BY dept");
        assertRefused(unsupported("UNION"),
            "SELECT COUNT(*) FROM g START WITH eid = 1 CONNECT BY eid = PRIOR eid + 1");
    }

    @Test
    public void anotherSetOperationNeedsAnAggregation() {
        assertRefused(REQUIRED, "SELECT dept FROM open_t UNION ALL SELECT dept FROM g");
        assertRefused(REQUIRED, "(SELECT dept FROM g) UNION ALL (SELECT dept FROM open_t)");
        assertRefused(REQUIRED, "SELECT dept FROM open_t EXCEPT SELECT dept FROM g");
        assertRefused(REQUIRED, "SELECT dept FROM open_t INTERSECT SELECT dept FROM g");
        assertRefused(REQUIRED, "SELECT dept FROM g MINUS SELECT dept FROM g");
        assertRefused(REQUIRED, "SELECT dept FROM g UNION ALL BY NAME SELECT dept FROM open_t");
        assertRefused(REQUIRED, "SELECT dept FROM g UNION BY NAME SELECT dept FROM open_t");
    }

    @Test
    public void aPivotIsRefused() {
        assertRefused(unsupported("PIVOT"), "SELECT * FROM g PIVOT (SUM(sal) FOR dept IN ('a', 'b'))");
        assertRefused(unsupported("PIVOT"), "SELECT COUNT(*) FROM g PIVOT (SUM(sal) FOR dept IN ('a', 'b'))");
        assertRefused(unsupported("PIVOT"), "SELECT * FROM g PIVOT (MAX(sal) FOR dept IN ('a', 'b'))");
        assertRefused(unsupported("PIVOT"), "SELECT * FROM g PIVOT (SUM(sal) FOR dept IN (ANY))");
        assertRows("[4,null]",
            "SELECT * FROM (SELECT dept, COUNT(*) c FROM g GROUP BY dept) PIVOT"
                + " (SUM(c) FOR dept IN ('a', 'b'))");
    }

    @Test
    public void aRecursiveRelationIsRefused() {
        assertRefused(unsupported("recursive CTE"),
            "WITH RECURSIVE r (e, d) AS (SELECT eid, dept FROM g WHERE eid = 1 UNION"
                + " ALL SELECT g.eid, g.dept FROM r JOIN g ON g.eid = r.e + 1) SELECT * FROM r");
        assertRefused(unsupported("recursive CTE"),
            "WITH RECURSIVE r (e) AS (SELECT 1 UNION ALL SELECT g.eid FROM r JOIN g ON"
                + " g.eid = r.e + 1) SELECT * FROM r");
        assertRefused(unsupported("recursive CTE"),
            "WITH RECURSIVE r (e) AS (SELECT 1 UNION ALL SELECT g.eid FROM r JOIN g ON"
                + " g.eid = r.e + 1) SELECT COUNT(*) FROM r");
        assertRefused(unsupported("recursive CTE"),
            "WITH RECURSIVE r (e) AS (SELECT eid FROM g WHERE eid < 5 UNION ALL SELECT"
                + " e + 100 FROM r WHERE e < 5) SELECT COUNT(*) FROM r");
        assertRows("[2]",
            "WITH RECURSIVE r (e) AS (SELECT COUNT(*) FROM g UNION ALL SELECT e - 1"
                + " FROM r WHERE e > 7) SELECT COUNT(*) FROM r");
    }

    @Test
    public void aSubquerysRowsAreRefused() {
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT (SELECT sal FROM g WHERE eid = 5)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE EXISTS (SELECT sal FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE NOT EXISTS (SELECT sal FROM g WHERE"
                + " g.dept = open_t.dept)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE dept NOT IN (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE dept = ANY (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE dept <> ALL (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE dept IN (SELECT dept FROM v)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE dept IN (SELECT dept FROM g UNION ALL"
                + " SELECT dept FROM t2)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM g WHERE dept IN (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t HAVING COUNT(*) > (SELECT sal FROM g WHERE eid = 1)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT title FROM open_t ORDER BY (SELECT sal FROM g WHERE eid = 1)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t JOIN t2 ON open_t.dept = t2.dept AND EXISTS"
                + " (SELECT 1 FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM (SELECT * FROM open_t WHERE dept IN (SELECT dept FROM g))");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT dept FROM g WHERE dept IN (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT COUNT(*) FROM open_t WHERE (dept, title) IN (SELECT dept,"
                + " sal::varchar FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT title, (SELECT sal FROM g WHERE g.dept = o.dept) FROM open_t o ORDER BY 1");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT ROW_NUMBER() OVER (ORDER BY sal) FROM g WHERE dept IN (SELECT dept"
                + " FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT dept FROM g UNION SELECT dept FROM g WHERE dept IN (SELECT dept FROM g)");
        assertRows("[360]", "SELECT (SELECT SUM(sal) FROM g)");
        assertRows("[null]", "SELECT (SELECT COUNT(*) FROM g WHERE dept = 'b')");
        assertRows("[8]", "SELECT (SELECT COUNT(*) FROM (SELECT * FROM g))");
        assertRows("[4]", "SELECT COUNT(*) FROM open_t WHERE EXISTS (SELECT COUNT(*) FROM g)");
        assertRows("[4]", "SELECT COUNT(*) FROM open_t WHERE EXISTS (SELECT dept FROM g GROUP BY dept)");
        assertRows("[1]", "SELECT COUNT(*) FROM open_t WHERE dept IN (SELECT dept FROM g GROUP BY dept)");
        assertRows("[6]", "SELECT COUNT(*) FROM g WHERE dept IN (SELECT dept FROM open_t)");
        assertRows("[4]", "SELECT COUNT(*) FROM g WHERE dept IN (SELECT dept FROM g GROUP BY dept)");
        assertRows("[4]", "SELECT COUNT(*) FROM g WHERE sal > (SELECT AVG(sal) FROM g)");
        assertRows("[a,1] [null,0]",
            "SELECT dept, (SELECT COUNT(*) FROM open_t o WHERE o.dept = g.dept) FROM g"
                + " GROUP BY dept ORDER BY 1");
    }

    @Test
    public void aDistinctMembershipSubqueryIsRefused() {
        assertRefused("SQL compilation error: Aggregation policy unsupported query pattern: use"
            + " GROUP BY instead of DISTINCT in subquery.",
            "SELECT COUNT(*) FROM open_t WHERE dept IN (SELECT DISTINCT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy unsupported query pattern: use"
            + " GROUP BY instead of DISTINCT in subquery.",
            "SELECT 1 WHERE EXISTS (SELECT DISTINCT dept FROM g)");
        assertRows("[a]", "SELECT (SELECT DISTINCT dept FROM g LIMIT 1)");
        assertRows("[1]",
            "SELECT COUNT(*) FROM open_t WHERE dept IN (SELECT dept FROM (SELECT"
                + " DISTINCT dept FROM g))");
        assertRows("[1]",
            "SELECT COUNT(*) FROM open_t WHERE dept IN (SELECT DISTINCT dept FROM g"
                + " GROUP BY dept)");
    }

    @Test
    public void aCorrelatedAggregateIsRefused() {
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 17",
            "SELECT o.title, (SELECT COUNT(*) FROM g WHERE g.dept = o.dept) FROM"
                + " open_t o ORDER BY 1");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated",
            "SELECT o.title, l.c FROM open_t o, LATERAL (SELECT COUNT(*) c FROM g"
                + " WHERE g.dept = o.dept) l ORDER BY 1");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 34",
            "SELECT title FROM open_t o WHERE (SELECT COUNT(*) FROM g WHERE g.dept ="
                + " o.dept) > 1");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 33",
            "SELECT title FROM open_t o WHERE EXISTS (SELECT COUNT(*) FROM g WHERE"
                + " g.dept = o.dept)");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 15",
            "SELECT title, (SELECT COUNT(*) FROM (SELECT * FROM g WHERE g.dept ="
                + " o.dept)) FROM open_t o");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 15",
            "SELECT title, (SELECT COUNT(*) FROM v WHERE v.dept = o.dept) FROM open_t o");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated",
            "SELECT o.title, l.* FROM open_t o, LATERAL (SELECT dept, COUNT(*) c FROM"
                + " g WHERE g.dept = o.dept GROUP BY dept) l");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated",
            "SELECT COUNT(*) FROM open_t o, LATERAL (SELECT sal FROM g WHERE g.dept ="
                + " o.dept) l");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 15",
            "SELECT title, (SELECT COUNT(*) FROM g WHERE g.dept = o.dept GROUP BY"
                + " dept) FROM open_t o ORDER BY 1");
        assertRefused("SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position 15",
            "SELECT title, (SELECT dept FROM g WHERE g.dept = o.dept GROUP BY dept)"
                + " FROM open_t o ORDER BY 1");
        assertRows("[x]",
            "SELECT title FROM open_t o WHERE EXISTS (SELECT g.dept FROM g WHERE"
                + " g.dept = o.dept GROUP BY g.dept)");
        assertRows("[x]",
            "SELECT title FROM open_t o WHERE dept IN (SELECT dept FROM g WHERE g.dept"
                + " = o.dept GROUP BY dept)");
        assertRows("[w,null] [x,4] [y,null] [z,null]",
            "SELECT title, (SELECT SUM(c) FROM (SELECT dept, COUNT(*) c FROM g GROUP"
                + " BY dept) q WHERE q.dept = o.dept) FROM open_t o ORDER BY 1");
        assertRows("[w,8] [x,8] [y,8] [z,8]",
            "SELECT title, l.c FROM open_t o, LATERAL (SELECT COUNT(*) c FROM g) l ORDER BY 1");
    }

    @Test
    public void aDistinctRankingIsRefused() {
        assertRefused("SQL compilation error:\nMissing window specification for function [ROW_NUMBER()].",
            "SELECT DISTINCT ROW_NUMBER() OVER (ORDER BY sal) FROM g");
        assertRefused("SQL compilation error:\nMissing window specification for function [ROW_NUMBER()].",
            "SELECT DISTINCT dept, COUNT(*) OVER (PARTITION BY dept) FROM g QUALIFY"
                + " ROW_NUMBER() OVER (ORDER BY sal) = 1");
        assertRefused("SQL compilation error:\nMissing window specification for function [NTILE(ENSURE_NULLABLE(2))].",
            "SELECT DISTINCT NTILE(2) OVER (ORDER BY sal) FROM g");
    }

    @Test
    public void aStatementReadingGuardedRowsIsRefused() {
        assertRefused(unsupported("UNION"), "UPDATE t2 SET n = g.sal FROM g WHERE t2.dept = g.dept");
        assertRefused(unsupported("UNION"), "UPDATE t2 SET n = 1 FROM (SELECT * FROM g) s WHERE t2.dept = s.dept");
        assertLeaks("M", "UPDATE t2 SET n = 1 FROM (SELECT MAX(sal) m FROM g) s WHERE t2.n = s.m");
        assertRefused(unsupported("UNION"), "UPDATE t2 SET n = 1 FROM v WHERE t2.dept = v.dept");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "UPDATE t2 SET n = (SELECT sal FROM g WHERE eid = 1)");
        assertLeaks("MAX(SAL)", "UPDATE t2 SET n = (SELECT MAX(sal) FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "UPDATE t2 SET n = 1 WHERE dept IN (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "UPDATE t2 SET n = 1 WHERE EXISTS (SELECT 1 FROM g WHERE g.dept = t2.dept)");
        assertRefused(unsupported("UNION"), "UPDATE t2 SET n = 1 FROM g WHERE 1 = 0");
        assertRefused(REQUIRED, "UPDATE t2 SET n = 1 FROM open_t o, g WHERE t2.dept = o.dept AND g.dept = o.dept");
        assertRefused(unsupported("UNION"), "DELETE FROM t2 USING g WHERE t2.dept = g.dept");
        assertRefused(unsupported("UNION"), "DELETE FROM t2 USING (SELECT * FROM g) s WHERE t2.dept = s.dept");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "DELETE FROM t2 WHERE dept IN (SELECT dept FROM g)");
        assertLeaks("MAX(SAL)", "DELETE FROM t2 WHERE n = (SELECT MAX(sal) FROM g)");
        assertRefused(REQUIRED, "MERGE INTO t2 USING g ON t2.dept = g.dept WHEN MATCHED THEN UPDATE SET n = 9");
        assertRefused(REQUIRED,
            "MERGE INTO t2 USING (SELECT * FROM g) s ON t2.dept = s.dept WHEN MATCHED"
                + " THEN DELETE");
        assertRefused(REQUIRED,
            "MERGE INTO t2 USING g ON t2.dept = g.dept WHEN NOT MATCHED THEN INSERT"
                + " (dept) VALUES (g.dept)");
        assertLeaks("M",
            "MERGE INTO t2 USING (SELECT MAX(sal) m FROM g) s ON t2.n = s.m WHEN"
                + " MATCHED THEN UPDATE SET n = 1");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "MERGE INTO t2 USING open_t o ON t2.dept = o.dept AND o.title = 'x' WHEN"
                + " MATCHED THEN UPDATE SET n = (SELECT sal FROM g LIMIT 1)");
        assertRefused(REQUIRED, "UPDATE g SET sal = sal + 1 WHERE eid = 1");
        assertRefused(unsupported("UNION"),
            "UPDATE g SET sal = 10 FROM open_t o WHERE g.dept = o.dept AND o.title ="
                + " 'x' AND eid = 1");
        assertLeaks("MIN(EID)", "UPDATE g SET sal = 10 WHERE eid = (SELECT MIN(eid) FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "UPDATE g SET sal = 10 WHERE eid IN (SELECT eid FROM g WHERE eid = 1)");
        assertRefused(REQUIRED,
            "MERGE INTO g USING t2 ON g.eid = t2.n AND 1 = 0 WHEN MATCHED THEN UPDATE"
                + " SET sal = 1");
        assertRefused(REQUIRED, "MERGE INTO g USING g h ON g.eid = h.eid WHEN MATCHED THEN UPDATE SET sal = h.sal");
        assertRefused(unsupported("UNION"), "DELETE FROM g USING t2 WHERE g.eid = t2.n AND 1 = 0");
        assertRefused(REQUIRED, "DELETE FROM g WHERE eid = 99");
        assertRefused(REQUIRED, "INSERT INTO g SELECT * FROM g WHERE eid = 1");
        assertRefused(REQUIRED, "UPDATE t2 SET n = 1 FROM g, open_t o WHERE t2.dept = o.dept AND g.dept = o.dept");
        assertRefused(REQUIRED,
            "UPDATE t2 SET n = 1 FROM g JOIN open_t o ON g.dept = o.dept WHERE t2.dept"
                + " = o.dept");
        assertRefused(unsupported("UNION"),
            "UPDATE t2 SET n = 1 FROM (SELECT g.dept FROM open_t o JOIN g ON g.dept ="
                + " o.dept) s WHERE t2.dept = s.dept");
        assertRefused(REQUIRED, "DELETE FROM t2 USING open_t o, g WHERE t2.dept = o.dept AND g.dept = o.dept");
        assertRefused(REQUIRED, "DELETE FROM g USING open_t o, t2 WHERE g.dept = o.dept AND t2.dept = o.dept");
        assertRefused(REQUIRED, "EXPLAIN USING TEXT SELECT * FROM g");
        assertRefused(REQUIRED, "CREATE TABLE made AS SELECT * FROM (SELECT * FROM g)");
        assertRefused(unsupported("UNION"), "CREATE TABLE made AS SELECT dept FROM g UNION SELECT dept FROM open_t");
        assertLeaks("M", "CREATE TABLE made AS SELECT MAX(sal) m FROM g");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "INSERT INTO t2 (dept) SELECT dept FROM open_t WHERE dept IN (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "INSERT INTO t2 (dept) VALUES ((SELECT dept FROM g LIMIT 1))");
        assertRefused(REQUIRED, "INSERT ALL INTO t2 (dept) SELECT dept FROM g");
        assertRefused(REQUIRED, "INSERT OVERWRITE INTO t2 SELECT dept, sal FROM g");
    }

    @Test
    public void aStatementReadingGroupsRuns() {
        engine.execute("UPDATE t2 SET n = s.c FROM (SELECT dept, COUNT(*) c FROM g GROUP BY dept) s"
            + " WHERE t2.dept = s.dept");
        assertRows("[a,4] [b,2]", "SELECT * FROM t2 ORDER BY 1");
        engine.execute("UPDATE t2 SET n = (SELECT COUNT(*) FROM g)");
        engine.execute("UPDATE t2 SET n = 1 WHERE dept IN (SELECT dept FROM g GROUP BY dept)");
        engine.execute("DELETE FROM t2 USING (SELECT dept FROM g GROUP BY dept) s WHERE t2.dept ="
            + " s.dept AND 1 = 0");
        engine.execute("MERGE INTO t2 USING (SELECT dept, COUNT(*) c FROM g GROUP BY dept) s ON"
            + " t2.dept = s.dept WHEN MATCHED THEN UPDATE SET n = s.c");
        engine.execute("INSERT INTO g VALUES ('d', 90, 9)");
        engine.execute("INSERT INTO g SELECT * FROM t2, (SELECT 1)");
        engine.execute("TRUNCATE TABLE g");
        assertRows("[a,4] [b,8]", "SELECT * FROM t2 ORDER BY 1");
    }

    @Test
    public void aViewIsCreatedAndRefusedWhereItIsRead() {
        engine.execute("CREATE VIEW w1 AS SELECT dept, ROW_NUMBER() OVER (ORDER BY sal) r FROM g");
        assertRefused("SQL compilation error: Aggregation with window functions is not supported"
            + " when the datasets have aggregation constraint attached.",
            "SELECT COUNT(*) FROM w1");
        engine.execute("CREATE VIEW w2 AS SELECT dept, COUNT(*) c FROM g GROUP BY ROLLUP (dept)");
        assertRefused(unsupported("grouping sets"), "SELECT * FROM w2");
        engine.execute("CREATE VIEW w3 AS SELECT dept FROM g UNION SELECT dept FROM open_t");
        assertRefused(unsupported("UNION"), "SELECT * FROM w3");
        engine.execute("CREATE VIEW w4 AS SELECT * FROM g PIVOT (SUM(sal) FOR dept IN ('a', 'b'))");
        assertRefused(unsupported("PIVOT"), "SELECT * FROM w4");
        engine.execute("CREATE VIEW w6 AS SELECT * FROM open_t WHERE dept IN (SELECT dept FROM g)");
        assertRefused("SQL compilation error: Aggregation policy violation: aggregation required in"
            + " subquery.",
            "SELECT * FROM w6");
        engine.execute("CREATE VIEW w7 AS SELECT dept, COUNT(*) c FROM g GROUP BY dept HAVING MAX(sal) > 1");
        assertLeaks("(MAX(G.SAL)) > 1", "SELECT * FROM w7");
        engine.execute("CREATE SECURE VIEW w8 AS SELECT * FROM g");
        assertRefused(REQUIRED, "SELECT * FROM w8");
        assertRefused("SQL compilation error: error line 1 at position 26\ninvalid identifier 'NOSUCH'",
            "CREATE VIEW bad AS SELECT nosuch FROM g");
    }

    @Test
    public void aMaterializedViewIsRefused() {
        assertRefused("SQL compilation error: Cannot perform operation because table 'G' has"
            + " aggregation policy attached.",
            "CREATE MATERIALIZED VIEW w9 AS SELECT * FROM g");
    }
}
