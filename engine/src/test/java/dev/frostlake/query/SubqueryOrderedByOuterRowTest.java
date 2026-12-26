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
 * The ORDER BY of a subquery reads the row around it as its other clauses do. An EXISTS never computes the ORDER BY
 * of its query, whatever it reads or faults on, once its names have compiled.
 */
public class SubqueryOrderedByOuterRowTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE o (i INT)");
        engine.execute("INSERT INTO o VALUES (1), (2)");
        engine.execute("CREATE TABLE g (i INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, 7), (2, 9)");
    }

    @Test
    public void anExistsDoesNotOrderItsRows() {
        assertCells(new String[][] {
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY o.i) FROM o",
                "true ;; true"},
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY (SELECT MAX(o.i) FROM g)) FROM o",
                "true ;; true"},
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY (SELECT v FROM g)) FROM o",
                "true ;; true"},
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY 1 / 0) FROM o",
                "true ;; true", ENGINE_ONLY},
            {"SELECT i FROM o WHERE EXISTS (SELECT 1 FROM g ORDER BY o.i) ORDER BY 1",
                "1 ;; 2", ENGINE_ONLY},
            {"SELECT i FROM o WHERE NOT EXISTS (SELECT 1 FROM g ORDER BY o.i DESC)",
                "", ENGINE_ONLY},
        });
    }

    @Test
    public void itsNamesAreCompiledAndAnAggregateStillMakesOneRow() {
        assertCells(new String[][] {
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY nosuch) FROM o",
                "REFUSED SQL compilation error: error line 1 at position 40 | invalid "
                + "identifier 'NOSUCH'", ENGINE_ONLY},
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY o.nosuch) FROM o",
                "REFUSED SQL compilation error: error line 1 at position 40 | invalid "
                + "identifier 'O.NOSUCH'", ENGINE_ONLY},
            {"SELECT EXISTS (SELECT 1 FROM g ORDER BY 5) FROM o",
                "REFUSED SQL compilation error: | [5] is not a valid order by expression", ENGINE_ONLY},
            {"SELECT EXISTS (SELECT 1 FROM g WHERE FALSE ORDER BY SUM(v)) FROM o",
                "true ;; true", ENGINE_ONLY},
            {"SELECT EXISTS (SELECT 1 FROM g WHERE FALSE ORDER BY v) FROM o",
                "false ;; false", ENGINE_ONLY},
        });
    }

    @Test
    public void aMembershipOrdersByTheOuterRow() {
        assertCells(new String[][] {
            {"SELECT i FROM o WHERE i IN (SELECT i FROM g ORDER BY o.i) ORDER BY 1",
                "1 ;; 2", ENGINE_ONLY},
            {"SELECT i FROM o WHERE i = ANY (SELECT i FROM g ORDER BY o.i) ORDER BY 1",
                "1 ;; 2", ENGINE_ONLY},
        });
    }

    @Test
    public void aLimitLeavesTheExistsAndRefusesTheValue() {
        assertCells(new String[][] {
            {"SELECT o.i, EXISTS (SELECT 1 FROM g ORDER BY o.i) AS x FROM o ORDER BY 1",
                "1|true ;; 2|true"},
            {"SELECT o.i, EXISTS (SELECT 1 FROM g ORDER BY o.i LIMIT 1) AS x FROM o ORDER BY 1",
                "1|true ;; 2|true"},
            {"SELECT o.i, (SELECT g.v FROM g ORDER BY o.i LIMIT 1) IS NULL AS x FROM o ORDER BY 1",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 13"},
            {"SELECT o.i, EXISTS (SELECT 1 FROM g ORDER BY o.i LIMIT 0) AS x FROM o ORDER BY 1",
                "1|false ;; 2|false", ENGINE_ONLY},
        });
    }
}
