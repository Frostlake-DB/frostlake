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

import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.operators.JoinOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A join binds tighter than the comma: the joins written after a comma-separated item join that item, and the comma pairs
 * their rows with what stands before it.
 */
public class CommaItemJoinPrecedenceTest extends MeasuredCellsTestSupport {

    @Test
    public void theRowsAnOuterJoinKeepsArePairedByTheComma() {
        engine.execute("CREATE TABLE a (i INT)");
        engine.execute("INSERT INTO a VALUES (1), (2)");
        engine.execute("CREATE TABLE b (k INT)");
        engine.execute("CREATE TABLE c (k INT)");
        engine.execute("INSERT INTO c VALUES (5)");
        assertCells(new String[][] {
            {"SELECT a.x, b.y, c.z FROM (SELECT 1 AS x) a, (SELECT 2 AS y) b RIGHT JOIN (SELECT 3 AS z) c ON "
                    + "b.y = c.z",
                "1|null|3"},
            {"SELECT * FROM a, b RIGHT JOIN c ON b.k = c.k ORDER BY 1",
                "1|null|5 ;; 2|null|5"},
            {"SELECT * FROM a, b FULL JOIN c ON b.k = c.k ORDER BY 1",
                "1|null|5 ;; 2|null|5"},
            {"SELECT * FROM a, (b RIGHT JOIN c ON b.k = c.k) ORDER BY 1",
                "1|null|5 ;; 2|null|5"},
            {"SELECT * FROM a, b LEFT JOIN c ON b.k = c.k",
                ""},
            {"SELECT a.i, b.k, c.k, d.i FROM a, b RIGHT JOIN c ON b.k = c.k, a d ORDER BY 1, 4",
                "1|null|5|1 ;; 1|null|5|2 ;; 2|null|5|1 ;; 2|null|5|2"},
            {"SELECT a.i, b.k, d.i FROM a, b RIGHT JOIN c ON b.k = c.k LEFT JOIN a d ON d.i = 2 ORDER BY 1",
                "1|null|2 ;; 2|null|2"},
            {"SELECT a.i, b.k, c.k FROM a, b RIGHT JOIN (c JOIN c c2 ON c.k = c2.k) ON b.k = c2.k ORDER BY 1",
                "1|null|5 ;; 2|null|5"},
            {"SELECT a.i, g.value FROM a, b RIGHT JOIN TABLE(SPLIT_TO_TABLE('p,q', ',')) g ON TRUE ORDER BY "
                    + "1, 2",
                "1|p ;; 1|q ;; 2|p ;; 2|q"},
            {"SELECT COUNT(*) FROM a, b RIGHT JOIN c ON b.k = c.k WHERE a.i = c.k - 4",
                "1"}
        });
    }

    @Test
    public void aMergedKeyReadsEitherSide() {
        engine.execute("CREATE TABLE a (i INT)");
        engine.execute("INSERT INTO a VALUES (70), (80), (90)");
        engine.execute("CREATE TABLE l (p INT, k INT)");
        engine.execute("INSERT INTO l VALUES (7, 70), (8, 80)");
        engine.execute("CREATE TABLE r (q INT, k INT)");
        engine.execute("INSERT INTO r VALUES (9, 70), (10, 90)");
        assertCells(new String[][] {
            {"SELECT a.i, k, l.k, r.k, p, q FROM a, l FULL JOIN r USING (k) WHERE a.i = k ORDER BY 1",
                "70|70|70|70|7|9 ;; 80|80|80|null|8|null ;; 90|90|null|90|null|10"},
            {"SELECT i, k FROM a, l RIGHT JOIN r USING (k) WHERE i = 80 ORDER BY k",
                "80|70 ;; 80|90"},
            {"SELECT i, p, q FROM a, l NATURAL JOIN r WHERE i = k",
                "70|7|9"}
        });
    }

    @Test
    public void aKeyFoundByNameIsTheItemsOwn() {
        engine.execute("CREATE TABLE n1 (x INT)");
        engine.execute("INSERT INTO n1 VALUES (1), (2)");
        engine.execute("CREATE TABLE n2 (y INT)");
        engine.execute("INSERT INTO n2 VALUES (7)");
        engine.execute("CREATE TABLE n3 (x INT, y INT)");
        engine.execute("INSERT INTO n3 VALUES (1, 7), (3, 7)");
        assertCells(new String[][] {
            {"SELECT n1.x, n3.x, n2.y FROM n1, n2 NATURAL JOIN n3 ORDER BY 1, 2",
                "1|1|7 ;; 1|3|7 ;; 2|1|7 ;; 2|3|7",
                ENGINE_ONLY},
            {"SELECT n1.x, m.x, n3.y FROM n1, n1 m JOIN n3 USING (x) ORDER BY 1",
                "1|1|7 ;; 2|1|7",
                ENGINE_ONLY}
        });
    }

    @Test
    public void anUpdateAndADeleteJoinTheirSourcesAlike() {
        engine.execute("CREATE TABLE a (i INT)");
        engine.execute("INSERT INTO a VALUES (1), (2)");
        engine.execute("CREATE TABLE b (k INT)");
        engine.execute("CREATE TABLE c (k INT)");
        engine.execute("INSERT INTO c VALUES (5)");
        engine.execute("CREATE TABLE u (i INT, w INT)");
        engine.execute("INSERT INTO u VALUES (1, 0), (2, 0), (3, 0)");
        engine.execute("UPDATE u SET w = c.k FROM a, b RIGHT JOIN c ON b.k = c.k WHERE u.i = a.i");
        assertAnswer("1|5 ;; 2|5 ;; 3|0", "SELECT * FROM u ORDER BY 1");
        engine.execute("DELETE FROM u USING a, b RIGHT JOIN c ON b.k = c.k WHERE u.i = a.i");
        assertAnswer("3|0", "SELECT * FROM u ORDER BY 1");
        engine.execute("UPDATE u SET w = x.i + 5 FROM a x, a y WHERE x.i = 2 AND y.i = 1");
        assertAnswer("3|7", "SELECT * FROM u ORDER BY 1");
    }

    @Test
    public void aConditionReadsItsOwnItemOnly() {
        assertCells(new String[][] {
            {"SELECT a.x FROM (SELECT 1 AS x) a, (SELECT 2 AS y) b JOIN (SELECT 1 AS z) c ON a.x = c.z",
                "REFUSED SQL compilation error: error line 1 at position 79 | invalid identifier 'A.X'"},
            {"SELECT a.x FROM (SELECT 1 AS x) a, (SELECT 2 AS y) b RIGHT JOIN (SELECT 1 AS z) c ON a.x = c.z",
                "REFUSED SQL compilation error: error line 1 at position 85 | invalid identifier 'A.X'"},
            // The account's answer for a LEFT and a CROSS join after a comma is not known.
            {"SELECT a.x FROM (SELECT 1 AS x) a, (SELECT 2 AS y) b LEFT JOIN (SELECT 1 AS z) c ON a.x = c.z",
                "REFUSED SQL compilation error: error line 1 at position 84 | invalid identifier 'A.X'",
                ENGINE_ONLY},
            {"SELECT a.x, b.y, c.z FROM (SELECT 1 AS x) a, (SELECT 2 AS y) b CROSS JOIN (SELECT 3 AS z) c",
                "1|2|3",
                ENGINE_ONLY}
        });
    }

    @Test
    public void aStarShowsTheMergedKeyFirst() {
        assertCells(new String[][] {
            {"SELECT * FROM (SELECT 1 AS k) a, (SELECT 2 AS k) b JOIN (SELECT 2 AS k) c USING (k)", "2|1"},
            {"SELECT * FROM (SELECT 1 AS i) a, (SELECT 2 AS k) b JOIN (SELECT 2 AS k) c USING (k)", "2|1"},
            {"SELECT * FROM (SELECT 1 AS k) a, (SELECT 2 AS k) b RIGHT JOIN (SELECT 3 AS k) c USING (k)", "3|1"},
            {"SELECT * FROM (SELECT 1 AS k) a, (SELECT 2 AS k) b FULL JOIN (SELECT 3 AS k) c USING (k) ORDER BY 1",
                "2|1 ;; 3|1",
                ENGINE_ONLY},
            {"SELECT *, COUNT(*) OVER () AS n FROM (SELECT 1 AS k) a, (SELECT 2 AS k) b FULL JOIN (SELECT 3 AS k) c "
                    + "USING (k) ORDER BY 1 DESC",
                "3|1|2 ;; 2|1|2",
                ENGINE_ONLY},
            {"SELECT * FROM (SELECT 9 AS z, 1 AS k) a, (SELECT 2 AS k, 5 AS p) b RIGHT JOIN (SELECT 3 AS k, 6 AS q) c "
                    + "USING (k), (SELECT 7 AS k) d",
                "3|9|1|null|6|7",
                ENGINE_ONLY}
        });
        assertEquals("K:NUMBER(1,0), I:NUMBER(1,0)", shape("SELECT * FROM (SELECT 1 AS i) a, (SELECT 2 AS k) b "
            + "RIGHT JOIN (SELECT 3 AS k) c USING (k)"));
    }

    @Test
    public void aGroupInParenthesesKeepsItsMergedKey() {
        assertCells(new String[][] {
            {"SELECT k, a.x FROM (SELECT 1 AS x) a JOIN ((SELECT 2 AS k) l RIGHT JOIN (SELECT 3 AS k) r USING (k)) "
                    + "ON TRUE",
                "3|1"},
            {"SELECT k, a.x, l.k, r.k FROM (SELECT 3 AS x) a JOIN ((SELECT 2 AS k) l FULL JOIN (SELECT 3 AS k) r "
                    + "USING (k)) ON a.x = k",
                "3|3|null|3",
                ENGINE_ONLY},
            {"SELECT a.x, k FROM (SELECT 3 AS x) a, (SELECT 2 AS k) l FULL JOIN (SELECT 3 AS k) r USING (k) "
                    + "WHERE a.x = k",
                "3|3"}
        });
    }

    @Test
    public void aLateralItemStandsOnTheLeftOfNoRightJoin() {
        final String refused = "REFUSED SQL compilation error: | Lateral View cannot be on the left side of join";
        assertCells(new String[][] {
            {"SELECT a.x, t.value, c.z FROM (SELECT 'p,q' AS x) a, LATERAL SPLIT_TO_TABLE(a.x, ',') t RIGHT JOIN "
                    + "(SELECT 'q' AS z) c ON t.value = c.z",
                refused},
            {"SELECT a.x, t.value, c.z FROM (SELECT 'p,q' AS x) a, LATERAL SPLIT_TO_TABLE(a.x, ',') t FULL JOIN "
                    + "(SELECT 'q' AS z) c ON t.value = c.z",
                refused,
                ENGINE_ONLY},
            {"SELECT * FROM (SELECT 1 AS x) a, LATERAL (SELECT a.x AS y) t RIGHT JOIN (SELECT 1 AS z) c ON t.y = c.z",
                refused,
                ENGINE_ONLY},
            {"SELECT a.x, t.value FROM (SELECT 'p,q' AS x) a, LATERAL SPLIT_TO_TABLE(a.x, ',') t JOIN "
                    + "(SELECT 'q' AS z) c ON t.value = c.z",
                "p,q|q"}
        });
        assertRefusedWith(1072, "42601", "SELECT 1 FROM (SELECT 'p,q' AS x) a, LATERAL SPLIT_TO_TABLE(a.x, ',') t "
            + "RIGHT JOIN (SELECT 'q' AS z) c ON t.value = c.z");
    }

    @Test
    public void aMergedKeyPairsRowsByItsValue() {
        engine.execute("CREATE TABLE a AS SELECT SEQ4() AS x FROM TABLE(GENERATOR(ROWCOUNT => 300))");
        engine.execute("CREATE TABLE l AS SELECT SEQ4() AS k FROM TABLE(GENERATOR(ROWCOUNT => 200))");
        engine.execute("CREATE TABLE r AS SELECT SEQ4() + 50 AS k FROM TABLE(GENERATOR(ROWCOUNT => 200))");
        for (final String from : new String[] {"a, l FULL JOIN r USING (k)", "l FULL JOIN r USING (k), a"}) {
            final long before = JoinOperator.pairsCompared();
            assertAnswer("250", "SELECT COUNT(*) FROM " + from + " WHERE a.x = k");
            if (!sessionLivesElsewhere()) {
                final long compared = JoinOperator.pairsCompared() - before;
                assertTrue(compared <= 400, "150 pairs share a key of l and r, 250 one of a: " + compared + " compared");
            }
        }
    }

    @Test
    public void anExplainedPlanJoinsTheItemFirst() {
        if (isLiveSnowflake()) {
            return;
        }
        engine.execute("CREATE TABLE a (i INT)");
        engine.execute("CREATE TABLE b (k INT)");
        engine.execute("CREATE TABLE c (k INT)");
        engine.execute("INSERT INTO a VALUES (1)");
        engine.execute("INSERT INTO b VALUES (1)");
        engine.execute("INSERT INTO c VALUES (1)");
        final String plan = answer("EXPLAIN USING TEXT SELECT * FROM a, b RIGHT JOIN c ON b.k = c.k");
        assertTrue(plan.indexOf("->CartesianJoin") > 0
            && plan.indexOf("->CartesianJoin") < plan.indexOf("->LeftOuterJoin"), plan);
    }

    private void assertRefusedWith(final int code, final String state, final String sql) {
        if (sessionLivesElsewhere()) {
            return;
        }
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        });
        final FailureCode read = FailureCode.of(refused);
        assertEquals(code + " " + state, read.code() + " " + read.state());
    }
}
