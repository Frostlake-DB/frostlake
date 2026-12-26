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
 * An IN over a query that joins a LATERAL query is refused wherever it is written: in a select list with no FROM,
 * over a derived relation of one row, in a join's ON and in an UPDATE's value.
 */
public class LateralMembershipPlacesTest extends MeasuredCellsTestSupport {

    @Test
    public void placesOfTheMembership() {
        engine.execute("CREATE TABLE u (k INT, v VARCHAR)");
        engine.execute("INSERT INTO u VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        engine.execute("CREATE TABLE t (id VARCHAR, n INT)");
        engine.execute("INSERT INTO t VALUES ('p1', 2), ('p2', 3), ('p3', NULL)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated",
            "SELECT 1 IN (SELECT l.v FROM u y, LATERAL (SELECT y.k v) l)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated",
            "SELECT x.n IN (SELECT l.v FROM u y, LATERAL (SELECT y.k v) l) FROM (SELECT 1 n) x");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 55",
            "SELECT x.id FROM t x JOIN u z ON z.k = x.n AND x.n IN (SELECT l.v FROM u y, LATERAL (SELECT y.k v) l)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated",
            "SELECT x.id FROM t x JOIN u z ON z.k = x.n AND 1 IN (SELECT l.v FROM u y, LATERAL (SELECT y.k v) l)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 20",
            "UPDATE t x SET n = (SELECT MAX(l.v) FROM u y, LATERAL (SELECT y.k v) l WHERE l.v = x.n)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 15",
            "SELECT x.n IN (SELECT l.v FROM u y, LATERAL (SELECT y.k v) l) FROM t x");
    }
}
