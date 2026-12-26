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
 * A value's subquery correlated by an equality reads NULL for an ARRAY_AGG, an ARRAY_UNIQUE_AGG, a LISTAGG and an
 * OBJECT_AGG where the outer row's key is NULL. Where the key is a value no inner row holds, a LISTAGG is the empty text
 * and an HLL and a COUNT are 0, as over no row in a query of their own and in one correlated by an inequality.
 */
public class JoinedAggregateOverNoRowTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE u (k INT, v VARCHAR)");
        engine.execute("INSERT INTO u VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        engine.execute("CREATE TABLE t (id VARCHAR, arr ARRAY, n INT)");
        engine.execute("INSERT INTO t SELECT 'p1', [1], 2 UNION ALL SELECT 'p2', [2], 3 UNION ALL SELECT 'p3', "
            + "[3], NULL");
    }

    @Test
    public void anOuterRowOfANullKeyReadsNull() {
        assertCells(new String[][] {
            {"SELECT x.id, (SELECT ARRAY_AGG(y.k) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|[2] ;; p2|[3] ;; p3|null"},
            {"SELECT x.id, (SELECT ARRAY_SIZE(ARRAY_AGG(y.k)) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|1 ;; p2|1 ;; p3|null"},
            {"SELECT x.id, (SELECT LISTAGG(y.v) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|b ;; p2|c ;; p3|null"},
            {"SELECT x.id, (SELECT OBJECT_AGG(y.v, y.k) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|{\"b\":2} ;; p2|{\"c\":3} ;; p3|null"},
            {"SELECT x.id, (SELECT ARRAY_UNIQUE_AGG(y.k) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|[2] ;; p2|[3] ;; p3|null"},
            {"SELECT x.id FROM t x WHERE (SELECT ARRAY_AGG(y.k) FROM u y WHERE y.k = x.n) IS NULL",
                "p3"},
            {"SELECT x.id FROM t x WHERE (SELECT ARRAY_AGG(y.k) FROM u y WHERE y.k = x.n) IS NOT NULL ORDER BY "
                + "1",
                "p1 ;; p2"},
        });
    }

    @Test
    public void anEmptyValueStaysWhereNoEqualityJoins() {
        assertCells(new String[][] {
            {"SELECT x.id, (SELECT COUNT_IF(y.k > 0) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|1 ;; p2|1 ;; p3|null"},
            {"SELECT ARRAY_AGG(y.k), LISTAGG(y.v) FROM u y WHERE FALSE",
                "[]|"},
            {"SELECT x.id, (SELECT ARRAY_AGG(y.k) FROM u y WHERE y.k > x.n) FROM t x ORDER BY 1",
                "p1|[3] ;; p2|[] ;; p3|[]"},
            {"SELECT x.id, (SELECT COUNT(*) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|1 ;; p2|1 ;; p3|0", ENGINE_ONLY},
        });
    }

    @Test
    public void theCallsFormsAndItsNeighboursFollow() {
        assertCells(new String[][] {
            {"SELECT x.id, (SELECT LISTAGG(y.v, ',') WITHIN GROUP (ORDER BY y.v) FROM u y WHERE x.n = y.k) "
                + "FROM t x ORDER BY 1",
                "p1|b ;; p2|c ;; p3|null", ENGINE_ONLY},
            {"SELECT x.id, (SELECT ARRAY_AGG(DISTINCT y.k) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|[2] ;; p2|[3] ;; p3|null", ENGINE_ONLY},
            {"SELECT x.id, (SELECT ARRAY_AGG(y.k) FROM u y WHERE y.k = x.n AND y.v = 'zz') FROM t x ORDER BY 1",
                "p1|[] ;; p2|[] ;; p3|null", ENGINE_ONLY},
            {"SELECT x.id, (SELECT ARRAY_AGG(NULLIF(y.k, y.k)) FROM u y WHERE y.k = x.n) FROM t x ORDER BY 1",
                "p1|[] ;; p2|[] ;; p3|null", ENGINE_ONLY},
            {"SELECT x.id, (SELECT ARRAY_AGG(y.k) FROM u y JOIN u z ON y.k = z.k WHERE y.k = x.n) FROM t x "
                + "ORDER BY 1",
                "p1|[2] ;; p2|[3] ;; p3|null", ENGINE_ONLY},
            {"SELECT x.id, ARRAY_SIZE((SELECT ARRAY_AGG(y.k) FROM u y WHERE y.k = x.n)) FROM t x ORDER BY 1",
                "p1|1 ;; p2|1 ;; p3|null", ENGINE_ONLY},
        });
    }

    @Test
    public void aKeyNoInnerRowHoldsReadsTheEmptyValue() {
        engine.execute("CREATE TABLE o (i INT)");
        engine.execute("INSERT INTO o VALUES (1), (2)");
        engine.execute("CREATE TABLE g (k INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, 7), (1, 8)");
        assertCells(new String[][] {
            {"SELECT o.i, (SELECT LISTAGG(v, ',') WITHIN GROUP (ORDER BY v) FROM g WHERE g.k = o.i) AS x FROM o ORDER BY 1",
                "1|7,8 ;; 2|"},
            {"SELECT o.i, (SELECT NVL(LISTAGG(v, ',') WITHIN GROUP (ORDER BY v), 'x') FROM g WHERE g.k = o.i) AS x FROM o "
                + "ORDER BY 1",
                "1|7,8 ;; 2|"},
            {"SELECT o.i, (SELECT HLL(v) FROM g WHERE g.k = o.i) AS x, (SELECT COUNT(v) FROM g WHERE g.k = o.i) AS y FROM o "
                + "ORDER BY 1",
                "1|2|2 ;; 2|0|0"},
            {"SELECT o.i, (SELECT ARRAY_AGG(v) WITHIN GROUP (ORDER BY v) FROM g WHERE g.k = o.i) AS x FROM o ORDER BY 1",
                "1|[7,8] ;; 2|[]", ENGINE_ONLY},
        });
    }
}
