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
 * An EXISTS or a value subquery whose select items open with an aggregate of the enclosing query is refused where the
 * plan reads the items - a DISTINCT, a grouping, an aggregate, a set operation - and answered where it reads none.
 */
public class CorrelatedOuterAggregateItemsTest extends MeasuredCellsTestSupport {

    @Test
    public void itemsReadAndUnread() {
        engine.execute("CREATE TABLE g (id INT)");
        engine.execute("INSERT INTO g VALUES (1), (2)");
        engine.execute("CREATE TABLE o (i INT)");
        engine.execute("INSERT INTO o VALUES (1)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 7",
            "SELECT EXISTS (SELECT DISTINCT (SELECT MAX(o.i) FROM g) FROM g) FROM o");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 7",
            "SELECT EXISTS (SELECT (SELECT MAX(o.i) FROM g) FROM g GROUP BY 1) FROM o");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 7",
            "SELECT EXISTS (SELECT MAX((SELECT MAX(o.i) FROM g)) FROM g) FROM o");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 23",
            "SELECT EXISTS (SELECT (SELECT MAX(o.i) FROM g) AS m FROM g HAVING m > 0) FROM o");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 23",
            "SELECT EXISTS (SELECT (SELECT MAX(o.i) FROM g) FROM g UNION SELECT 1) FROM o");
        assertAnswer("true",
            "SELECT EXISTS (SELECT (SELECT MAX(o.i) FROM g) FROM g) FROM o");
    }

    @Test
    public void aDerivedItem() {
        engine.execute("CREATE TABLE g (id INT)");
        engine.execute("INSERT INTO g VALUES (1), (2)");
        engine.execute("CREATE TABLE o (i INT)");
        engine.execute("INSERT INTO o VALUES (1)");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 31",
            "SELECT (SELECT x FROM (SELECT (SELECT MAX(o.i) FROM g g2) AS x)) FROM o");
    }
}
