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
 * An AGGREGATION POLICY holds through whatever a query reads the table: groups below the floor are folded, and a query
 * that aggregates nothing hands out no row of the table, read through a derived table, a CTE, a view, a join or a
 * stream. Only UNPIVOT and MATCH_RECOGNIZE answer rows it guards no more.
 */
public class AggregationPolicyReachTest extends AggregationPolicyCases {

    private void assertRefused(final String sql) {
        assertRefused(REQUIRED, sql);
    }

    @Test
    public void groupByAllFoldsSmallGroups() {
        assertRows("[a,4] [null,4]", "SELECT dept, COUNT(*) FROM g GROUP BY ALL ORDER BY dept");
    }

    /** One grouping set folds as a plain grouping does; more of them are refused. */
    @Test
    public void onlyOneGroupingSetIsAnswered() {
        for (final String grouping : new String[] {"ROLLUP (dept)", "CUBE (dept)", "GROUPING SETS ((dept), ())"}) {
            assertRefused(unsupported("grouping sets"), "SELECT dept, GROUPING(dept) AS gr, COUNT(*) FROM g GROUP BY "
                + grouping + " ORDER BY gr, dept");
        }
        assertRows("[null,360]", "SELECT eid, SUM(sal) FROM g GROUP BY GROUPING SETS ((eid))");
    }

    /** What an item, a HAVING or an ORDER BY computes over a key reads NULL on the remainder's row. */
    @Test
    public void nothingComputedOverAKeyShowsAFoldedOne() {
        assertRows("[A,a4] [null,null]", "SELECT UPPER(dept), dept || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("", "SELECT COUNT(*) FROM g GROUP BY dept HAVING dept = 'b'");
        assertRows("[4]", "SELECT COUNT(*) FROM g GROUP BY dept HAVING UPPER(dept) IS NULL");
    }

    /** One group of the whole relation is held to the floor as any other group is. */
    @Test
    public void anAggregateOverTooFewRowsReadsNull() {
        assertRows("[null,null]", "SELECT SUM(sal), COUNT(*) FROM g WHERE dept = 'b'");
        assertRows("[100,4]", "SELECT SUM(sal), COUNT(*) FROM g WHERE dept = 'a'");
        assertRows("[null,null]", "SELECT SUM(sal), COUNT(*) FROM g WHERE dept = 'z'");
    }

    @Test
    public void aDerivedRelationsRowsAreRefused() {
        assertRefused("SELECT * FROM (SELECT * FROM g)");
        assertRefused("SELECT s + 1 FROM (SELECT sal AS s FROM g) d (s)");
        assertRefused("WITH c AS (SELECT * FROM g) SELECT * FROM c");
        assertRefused("WITH c AS (SELECT * FROM g), d AS (SELECT dept FROM c) SELECT * FROM d");
        assertRefused("SELECT * FROM v");
        assertRefused("SELECT dept FROM v LIMIT 0");
        assertRefused("SELECT a FROM g AS x (a, b, c)");
        assertRefused("SELECT l.* FROM open_t o, LATERAL (SELECT sal FROM g WHERE g.dept = o.dept) l");
    }

    @Test
    public void aDerivedRelationsGroupsAreFolded() {
        for (final String source : new String[] {"(SELECT * FROM g)", "(SELECT dept FROM g)", "v",
                                                 "(SELECT * FROM (SELECT dept, eid FROM g))"}) {
            assertRows("[a,4] [null,4]", "SELECT dept, COUNT(*) FROM " + source + " GROUP BY dept ORDER BY dept");
            assertRows("[a] [null]", "SELECT DISTINCT dept FROM " + source + " ORDER BY dept");
        }
        assertRows("[a,4] [null,4]", "WITH c AS (SELECT * FROM g)"
            + " SELECT dept, COUNT(*) FROM c GROUP BY dept ORDER BY dept");
    }

    /** What a query has aggregated, another reads as it likes. */
    @Test
    public void anAggregatedRelationIsReadFreely() {
        final String grouped = "SELECT dept, COUNT(*) AS n FROM g GROUP BY dept";
        assertRows("[a,4] [null,4]", "SELECT * FROM (" + grouped + ") ORDER BY dept");
        assertRows("[a,4] [null,4]", "WITH c AS (" + grouped + ") SELECT * FROM c ORDER BY dept");
        engine.execute("CREATE VIEW grouped AS " + grouped);
        assertRows("[a,4] [null,4]", "SELECT * FROM grouped ORDER BY dept");
        assertRows("[a] [null]", "SELECT * FROM (SELECT DISTINCT dept FROM g) ORDER BY dept");
        assertRows("[a,4] [null,4]", "SELECT DISTINCT dept, COUNT(*) FROM g GROUP BY dept ORDER BY dept");
    }

    @Test
    public void aJoinsRowsAreRefused() {
        assertRefused("SELECT g.sal FROM open_t JOIN g ON g.dept = open_t.dept");
        assertRefused("SELECT x.sal, y.sal FROM g x JOIN g y ON x.eid = y.eid");
        assertRefused("SELECT open_t.title FROM open_t, g WHERE g.dept = open_t.dept");
        assertRefused("SELECT g.sal, f.value FROM g, LATERAL FLATTEN(INPUT => ARRAY_CONSTRUCT(1, 2)) f");
    }

    /** A join repeats a row, and a repeated row is counted once. */
    @Test
    public void aJoinDoesNotMakeAGroupLarger() {
        // b's two rows meet two of open_t: four joined rows of two rows of g.
        assertRows("[a,4] [null,null]", "SELECT g.dept, COUNT(*) FROM g JOIN open_t o ON g.dept = o.dept"
            + " GROUP BY g.dept ORDER BY 1");
        // Every row of g meets each row of its own department: 16, 4 and 4 rows of 4, 2 and 2.
        assertRows("[a,16] [null,8]", "SELECT x.dept, COUNT(*) FROM g x JOIN g y ON x.dept = y.dept"
            + " GROUP BY x.dept ORDER BY 1");
        assertRows("[a] [null]", "SELECT DISTINCT x.dept FROM g x JOIN g y ON x.dept = y.dept ORDER BY 1");
    }

    /** Rows alike are as many as the table holds, and a row an outer join supplies is none of them. */
    @Test
    public void aJoinCountsRowsAlikeAndNoRowOfNulls() {
        engine.execute("CREATE TABLE alike (k VARCHAR)");
        engine.execute("INSERT INTO alike VALUES ('p'),('p'),('p'),('q'),('q')");
        engine.execute("ALTER TABLE alike SET AGGREGATION POLICY ap_3");
        engine.execute("CREATE TABLE ks (k VARCHAR, n NUMBER)");
        engine.execute("INSERT INTO ks VALUES ('p',1),('q',1),('q',2),('r',1),('r',2),('r',3)");
        assertRows("[p,3] [null,null]", "SELECT ks.k, COUNT(*) FROM ks JOIN alike a ON a.k = ks.k"
            + " GROUP BY ks.k ORDER BY 1");
        assertRows("[p,3] [null,null]", "SELECT ks.k, COUNT(*) FROM ks LEFT JOIN alike a ON a.k = ks.k"
            + " GROUP BY ks.k ORDER BY 1");
    }

    @Test
    public void aPivotAndAHierarchyAreRefused() {
        assertRefused(unsupported("PIVOT"), "SELECT * FROM g PIVOT (SUM(sal) FOR dept IN ('a', 'b'))");
        assertRefused(unsupported("UNION"), "SELECT eid FROM g START WITH eid = 1 CONNECT BY eid = PRIOR eid + 1");
        assertRefused(unsupported("UNION"), "SELECT DISTINCT dept FROM g"
            + " CONNECT BY eid = PRIOR eid + 1 AND dept = PRIOR dept ORDER BY dept");
    }

    /** What UNPIVOT and MATCH_RECOGNIZE make of the rows is read as any other relation is. */
    @Test
    public void unpivotedAndMatchedRowsAreRead() {
        assertRows("[a,8] [b,4] [c,4]", "SELECT dept, COUNT(*) FROM g UNPIVOT (v FOR n IN (sal, eid))"
            + " GROUP BY dept ORDER BY dept");
        assertRows("[b,5] [b,6] [b,50] [b,60]", "SELECT dept, v FROM g UNPIVOT (v FOR n IN (sal, eid))"
            + " WHERE dept = 'b' ORDER BY v");
        assertRows("[8]", "SELECT COUNT(*) FROM g MATCH_RECOGNIZE (PARTITION BY dept ORDER BY eid"
            + " MEASURES FIRST(sal) AS s ONE ROW PER MATCH PATTERN (x) DEFINE x AS sal > 0)");
    }

    @Test
    public void aSetOperationsArmsAreJudged() {
        assertRefused("SELECT dept FROM open_t UNION ALL SELECT dept FROM g");
        assertRefused(unsupported("UNION"), "SELECT dept FROM open_t UNION SELECT dept FROM g");
        assertRefused("(SELECT dept FROM g) UNION ALL (SELECT dept FROM open_t)");
        assertRefused("(SELECT dept FROM g)");
        assertRefused("SELECT * FROM (SELECT dept FROM open_t UNION ALL SELECT dept FROM g)");
        assertRows("[4] [8]", "SELECT COUNT(*) FROM open_t UNION ALL SELECT COUNT(*) FROM g ORDER BY 1");
        assertRows("[a] [null]", "SELECT dept FROM open_t WHERE dept = 'z' UNION ALL"
            + " SELECT dept FROM g GROUP BY dept ORDER BY dept");
    }

    @Test
    public void aRecursiveRelationsRowsAreRefused() {
        assertRefused(unsupported("recursive CTE"), "WITH RECURSIVE r (e, d) AS (SELECT eid, dept FROM g WHERE eid = 1"
            + " UNION ALL SELECT g.eid, g.dept FROM r JOIN g ON g.eid = r.e + 1) SELECT * FROM r");
        assertRefused(unsupported("recursive CTE"), "WITH RECURSIVE r (e) AS (SELECT 1 UNION ALL"
            + " SELECT g.eid FROM r JOIN g ON g.eid = r.e + 1) SELECT * FROM r");
    }

    @Test
    public void aSelectItemsSubqueryHandsOutNoRow() {
        assertRefused(SUBQUERY_REQUIRED, "SELECT (SELECT sal FROM g WHERE eid = 5)");
        assertLeaks("MAX(SAL)", "SELECT o.title, (SELECT MAX(sal) FROM g WHERE g.dept = o.dept) FROM open_t o");
        assertRows("[360]", "SELECT (SELECT SUM(sal) FROM g)");
        assertRefused(SUBQUERY_REQUIRED, "SELECT COUNT(*) FROM open_t WHERE EXISTS (SELECT sal FROM g)");
        assertRows("[4]", "SELECT COUNT(*) FROM open_t WHERE EXISTS (SELECT COUNT(*) FROM g)");
    }

    @Test
    public void rowsAreNotWrittenToAnotherTable() {
        engine.execute("CREATE TABLE copied (dept VARCHAR)");
        assertRefused("CREATE TABLE made AS SELECT * FROM (SELECT * FROM g)");
        assertRefused("INSERT INTO copied WITH c AS (SELECT * FROM g) SELECT dept FROM c");
        engine.execute("INSERT INTO copied SELECT dept FROM g GROUP BY ALL");
        assertRows("[a] [null]", "SELECT dept FROM copied ORDER BY dept");
    }

    /** An entity key counts its values wherever the relation read still holds it. */
    @Test
    public void anEntityKeyIsCountedThroughWhatHandsItOn() {
        engine.execute("ALTER TABLE g SET AGGREGATION POLICY ap_3 ENTITY KEY (dept) FORCE");
        // Three departments in all, and every one of them in neither half: 1, 3 | 5 | 7 and 2, 4 | 6 | 8 hold three.
        assertRows("[0,4] [1,4]", "SELECT odd, COUNT(*) FROM halves GROUP BY odd ORDER BY odd");
        assertRows("[null,8]", "SELECT eid, COUNT(*) FROM (SELECT eid, dept FROM g) GROUP BY eid");
        assertRows("[null,8]", "SELECT d, COUNT(*) FROM halves GROUP BY ALL");
        assertRows("[null,8]", "WITH c (x) AS (SELECT dept FROM g)"
            + " SELECT x = 'a', COUNT(*) FROM c GROUP BY 1");
        assertRows("[null]", "SELECT DISTINCT eid FROM (SELECT eid, dept FROM g) ORDER BY eid");
    }

    @Test
    public void aViewsOwnPolicyIsHeldThroughADerivedTable() {
        engine.execute("CREATE TABLE plain_t AS SELECT * FROM open_t");
        engine.execute("CREATE VIEW guarded AS SELECT * FROM plain_t");
        engine.execute("ALTER VIEW guarded SET AGGREGATION POLICY ap_3");
        assertRefused("SELECT * FROM (SELECT * FROM guarded)");
        assertRows("[null,4]", "SELECT dept, COUNT(*) FROM (SELECT * FROM guarded) GROUP BY dept");
    }

    @Test
    public void aStreamsRowsAreRefused() {
        engine.execute("CREATE STREAM st ON TABLE g");
        engine.execute("INSERT INTO g VALUES ('e',1,9),('e',2,10)");
        assertRefused("SELECT sal FROM st");
        assertRows("[null,null]", "SELECT dept, COUNT(*) FROM st GROUP BY dept");
    }

    @Test
    public void aPolicyThatConstrainsNothingLetsEveryFormThrough() {
        engine.execute("ALTER TABLE g SET AGGREGATION POLICY ap_none FORCE");
        assertRows("[a,4] [b,2] [c,2]", "SELECT dept, COUNT(*) FROM g GROUP BY ALL ORDER BY dept");
        assertRows("[a,4] [b,2] [c,2] [null,8]", "SELECT dept, COUNT(*) FROM g GROUP BY ROLLUP (dept) ORDER BY dept");
        assertRows("[5] [6]", "WITH c AS (SELECT * FROM g) SELECT eid FROM c WHERE dept = 'b' ORDER BY eid");
        assertRows("[110]", "SELECT SUM(sal) FROM g WHERE dept = 'b'");
    }
}
