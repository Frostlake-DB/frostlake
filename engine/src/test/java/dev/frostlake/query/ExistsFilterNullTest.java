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

/**
 * A positive EXISTS standing as a value over no relation, or over one relation of one row, folds into its filter and
 * keeps the filter's NULL where every conjunct compares a bare outer column with what reads nothing of the outer row.
 * Computed outer operands, an OR, an IN list, DISTINCT, grouping, two relations, a table of two rows and NOT EXISTS
 * stay two-valued. Every answer is live-verified.
 */
public class ExistsFilterNullTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE OR REPLACE TABLE t (id VARCHAR, n INT, s VARCHAR)");
        engine.execute(
            "INSERT INTO t SELECT 'p1', 2, 'a' UNION ALL SELECT 'p2', 3, 'b' UNION ALL SELECT 'p3', NULL, NULL");
        engine.execute("CREATE OR REPLACE TABLE u (k INT)");
        engine.execute("INSERT INTO u VALUES (1)");
        engine.execute("CREATE OR REPLACE TABLE u2 (k INT)");
        engine.execute("INSERT INTO u2 VALUES (1), (2)");
    }

    @Test
    public void aFilterOverTheOuterRowKeepsItsNull() {
        final String folded = "p1|false ;; p2|true ;; p3|null";
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v) d WHERE d.v > 2) FROM t x ORDER BY 1");
        assertAnswer(folded,
            "SELECT x.id, EXISTS (SELECT 1 FROM LATERAL (SELECT x.n v) l WHERE l.v > 2) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 AND 1 = 1) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n BETWEEN 3 AND 4) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE 2 < x.n) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 AND x.s = 'b') FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, (EXISTS (SELECT 1 WHERE x.n > 2)) OR FALSE FROM t x ORDER BY 1");
        assertAnswer("p1|true ;; p2|false ;; p3|null",
            "SELECT x.id, EXISTS (SELECT 1 WHERE x.n <> 3) FROM t x ORDER BY 1");
        assertAnswer("p1|true ;; p2|false ;; p3|null",
            "SELECT x.id, NOT (EXISTS (SELECT 1 WHERE x.n > 2) OR FALSE) FROM t x ORDER BY 1");
    }

    @Test
    public void aRelationOfOneRowFoldsToo() {
        final String folded = "p1|false ;; p2|true ;; p3|null";
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 FROM u y WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT * FROM u WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 FROM u WHERE x.n > 2 AND u.k = 1) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT 1 w) e WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer("p1|true ;; p2|true ;; p3|null",
            "SELECT x.id, EXISTS (SELECT 1 FROM u WHERE u.k < x.n) FROM t x ORDER BY 1");
        assertAnswer("p1|false ;; p2|false ;; p3|false",
            "SELECT x.id, EXISTS (SELECT 1 FROM u WHERE x.n > 2 AND u.k = 7) FROM t x ORDER BY 1");
    }

    @Test
    public void otherShapesStayTwoValued() {
        final String twoValued = "p1|false ;; p2|true ;; p3|false";
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 FROM u2 y WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer(twoValued,
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v) d, (SELECT 1 w) e WHERE d.v > 2) FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR x.n < 0) FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n IN (3, 4)) FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 WHERE x.s LIKE 'b%') FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n + 1 > 3) FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 WHERE COALESCE(x.n, 0) > 2) FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT DISTINCT 1 WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer(twoValued, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 GROUP BY 1) FROM t x ORDER BY 1");
        assertAnswer(twoValued,
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n + 1 v) d WHERE d.v > 3) FROM t x ORDER BY 1");
        assertAnswer(twoValued,
            "SELECT x.id, EXISTS (SELECT 1 FROM TABLE(FLATTEN(INPUT => [1])) f WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer("p1|false ;; p2|false ;; p3|false",
            "SELECT x.id, EXISTS (SELECT 1 WHERE x.s > x.id) FROM t x ORDER BY 1");
        assertAnswer("p1|false ;; p2|false ;; p3|false",
            "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > NULL) FROM t x ORDER BY 1");
        assertAnswer("false", "SELECT EXISTS (SELECT 1 WHERE NULL)");
    }

    @Test
    public void aDisjunctReadingNothingOfTheOuterRowFoldsAway() {
        final String folded = "p1|false ;; p2|true ;; p3|null";
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR FALSE) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE FALSE OR x.n > 2) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR 1 = 0) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR NOT TRUE) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR 'a' = 'b') FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR FALSE OR FALSE) FROM t x ORDER BY 1");
        assertAnswer(folded,
            "SELECT x.id, EXISTS (SELECT 1 WHERE (x.n > 2 OR FALSE) AND x.n < 9) FROM t x ORDER BY 1");
        assertAnswer(folded,
            "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2 OR x.n IS NULL AND FALSE) FROM t x ORDER BY 1");
        assertAnswer(folded, "SELECT x.id, EXISTS (SELECT 1 FROM u WHERE x.n > 2 OR u.k = 7) FROM t x ORDER BY 1");
        assertAnswer("p1|false ;; p2|true ;; p3|false",
            "SELECT x.id, EXISTS (SELECT 1 WHERE x.n + 1 > 3 OR FALSE) FROM t x ORDER BY 1");
    }

    @Test
    public void aColumnCastForTheComparisonStaysTwoValued() {
        engine.execute(
            "CREATE OR REPLACE TABLE tc (id VARCHAR, n INT, d NUMBER(10,2), f FLOAT, s VARCHAR, n1 NUMBER(10,1))");
        engine.execute("INSERT INTO tc SELECT 'p1', 2, 2, 2, '2', 2 UNION ALL SELECT 'p2', 3, 3, 3, '3', 3 UNION ALL "
            + "SELECT 'p3', NULL, NULL, NULL, NULL, NULL");
        final String cast = "p1|false ;; p2|true ;; p3|false";
        final String kept = "p1|false ;; p2|true ;; p3|null";
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2.5) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE 2.5 < x.n) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2.50) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2::NUMBER(10,1)) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2::FLOAT) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n BETWEEN 2.5 AND 4) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.d > 2.555) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n1 > 2.55) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 WHERE x.s > 2) FROM tc x ORDER BY 1");
        assertAnswer(cast, "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v) e WHERE e.v > 2.5) FROM tc x ORDER BY 1");
        assertAnswer("p1|true ;; p2|true ;; p3|false",
            "SELECT x.id, EXISTS (SELECT 1 FROM u WHERE u.k + 0.5 < x.n) FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2.0) FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > '2') FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n > 2e0) FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.d > 2.5) FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.f > 2.5) FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.n1 > 2.5) FROM tc x ORDER BY 1");
        assertAnswer(kept, "SELECT x.id, EXISTS (SELECT 1 WHERE x.s > '2') FROM tc x ORDER BY 1");
    }

    @Test
    public void anUpdatesSetValueKeepsTheNull() {
        engine.execute("CREATE OR REPLACE TABLE tu (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO tu VALUES (1, 2, TRUE, 'x'), (NULL, 3, FALSE, 'y'), (2, 5, NULL, 'z')");
        engine.execute("UPDATE tu SET b = NOT EXISTS (SELECT 1 FROM u WHERE u.k = tu.k)");
        assertAnswer("1|false ;; 2|true ;; null|true", "SELECT k, b FROM tu ORDER BY k");
        engine.execute("UPDATE tu SET b = EXISTS (SELECT 1 FROM u WHERE u.k = tu.k)");
        assertAnswer("1|true ;; 2|false ;; null|null", "SELECT k, b FROM tu ORDER BY k");
    }

    @Test
    public void notExistsStaysTwoValued() {
        assertAnswer("p1|true ;; p2|false ;; p3|true",
            "SELECT x.id, NOT EXISTS (SELECT 1 WHERE x.n > 2) FROM t x ORDER BY 1");
        assertAnswer("p1|true ;; p2|false ;; p3|true",
            "SELECT x.id, NOT (EXISTS (SELECT 1 WHERE x.n > 2)) FROM t x ORDER BY 1");
        assertAnswer("p1 ;; p3", "SELECT x.id FROM t x WHERE NOT EXISTS (SELECT 1 WHERE x.n > 2) ORDER BY 1");
        assertAnswer("p2", "SELECT x.id FROM t x WHERE EXISTS (SELECT 1 WHERE x.n > 2) ORDER BY 1");
        assertAnswer("p1|n ;; p2|y ;; p3|n",
            "SELECT x.id, IFF(EXISTS (SELECT 1 WHERE x.n > 2), 'y', 'n') FROM t x ORDER BY 1");
    }
}
