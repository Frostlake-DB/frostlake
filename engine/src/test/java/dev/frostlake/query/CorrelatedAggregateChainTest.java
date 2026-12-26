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
 * An aggregate subquery nested in another's filter, reading the relation two levels out through the filter that
 * carries it, and an outer column joined to an inner one in a constant's function or a concatenation.
 */
public class CorrelatedAggregateChainTest extends MeasuredCellsTestSupport {

    @Test
    public void chainOfAggregates() {
        engine.execute("CREATE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE TABLE i (k INT, val INT)");
        engine.execute("INSERT INTO i VALUES (1, 10), (2, 20), (2, 21), (NULL, 30), (3, NULL)");
        engine.execute("CREATE TABLE one (k INT, val INT)");
        engine.execute("INSERT INTO one VALUES (2, 7)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 12",
            "SELECT id, (SELECT COUNT(*) FROM i WHERE i.k = o.k AND i.k = (SELECT MAX(k) FROM one WHERE one.k = "
            + "(SELECT MAX(k) FROM nn WHERE nn.k = i.k))) FROM o ORDER BY id");
        assertAnswer("",
            "SELECT k FROM i WHERE i.k = (SELECT MAX(k) + MIN(k) FROM one WHERE one.k = (SELECT MAX(k) FROM nn WHERE "
            + "nn.k = i.k))");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 71",
            "SELECT k FROM i WHERE i.k = (SELECT MAX(k) + 1 FROM one WHERE one.k = (SELECT MAX(k) FROM nn WHERE "
            + "nn.k = i.k))");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 67",
            "SELECT k FROM i WHERE i.k = (SELECT MAX(k) FROM one WHERE one.k = (SELECT MAX(k) FROM nn WHERE nn.k = "
            + "i.k))");
        assertAnswer("2 ;; 4",
            "SELECT o.id FROM o WHERE EXISTS (SELECT 1 FROM one f WHERE (o.k + f.val) = 9) ORDER BY id");
        assertAnswer("1 ;; 2 ;; 3 ;; 4 ;; 5",
            "SELECT id FROM o WHERE EXISTS (SELECT 1 FROM i WHERE EXISTS (SELECT o.k WHERE i.k = 1)) ORDER BY id");
    }

    @Test
    public void sidesJoinedInOneExpression() {
        engine.execute("CREATE TABLE f (ckey VARCHAR, finding_ids ARRAY)");
        engine.execute("INSERT INTO f SELECT 'c1', ['a', 'b']");
        engine.execute("CREATE TABLE e (fid VARCHAR)");
        engine.execute("INSERT INTO e VALUES ('a'), ('b'), ('z')");
        assertAnswer("0",
            "SELECT COUNT(*) FROM e WHERE EXISTS (SELECT 1 FROM f WHERE ARRAY_CONTAINS((e.fid || f.ckey)::VARIANT, "
            + "f.finding_ids))");
        assertAnswer("1",
            "SELECT COUNT(*) FROM e WHERE EXISTS (SELECT 1 FROM f WHERE (e.fid || f.ckey) = 'ac1')");
    }

    @Test
    public void starOverASetOperation() {
        engine.execute("CREATE TABLE t (id VARCHAR, n INT)");
        engine.execute("INSERT INTO t VALUES ('p1', 2), ('p2', 3), ('p3', NULL)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 13",
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT * FROM (SELECT x.n v UNION ALL SELECT 5)) d WHERE d.v > 2) "
            + "FROM t x ORDER BY 1");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 13",
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v UNION ALL SELECT 5) d WHERE d.v > 2) FROM t x ORDER BY "
            + "1");
    }
}
