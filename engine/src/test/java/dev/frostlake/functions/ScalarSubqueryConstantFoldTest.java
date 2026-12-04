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

package dev.frostlake.functions;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A select item's scalar subquery that reads no relation and filters nothing folds its constant arithmetic with the
 * item: a product its type cannot hold is refused while the statement compiles, whether or not a row reaches the
 * select list — under a WHERE that keeps no row, over an empty table, in a grouped select, behind LIMIT 0, in a CASE
 * branch a column chooses, in a derived table or a view the statement reads. Such a subquery in a WHERE, an ORDER
 * BY, an EXISTS or a branch a constant condition never takes is not folded, nor in an operand of a UNION, nor in an
 * item nobody reads. Every answer is live-verified.
 */
public class ScalarSubqueryConstantFoldTest extends MeasuredCellsTestSupport {

    private static final String PRODUCT = "1e17::NUMBER(38,3) * 1e17::NUMBER(38,3)";

    private static final String REFUSED = "REFUSED Numeric value '10000000000000000000000000000000000' is not "
        + "recognized";

    private void tables() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE e (id INT)");
    }

    @Test
    public void foldedWhereNoRowReachesTheItem() {
        tables();
        assertCells(new String[][] {
            {"SELECT (SELECT " + PRODUCT + ") WHERE 1 = 0", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") AS y WHERE 1 = 0", REFUSED},
            {"SELECT (SELECT (SELECT " + PRODUCT + ")) WHERE 1 = 0", REFUSED},
            {"SELECT (SELECT -" + PRODUCT + ") FROM e",
                "REFUSED Numeric value '-10000000000000000000000000000000000' is not recognized"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE 1 = 0", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM e", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") LIMIT 0", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") HAVING 1 = 0", REFUSED},
            {"SELECT (SELECT " + PRODUCT + ") FROM p GROUP BY id HAVING 1 = 0", REFUSED},
            {"SELECT id, (SELECT " + PRODUCT + ") FROM e GROUP BY id", REFUSED},
            {"SELECT CASE WHEN id > 0 THEN (SELECT " + PRODUCT + ") END FROM p WHERE 1 = 0", REFUSED},
            {"SELECT ARRAY_CONSTRUCT((SELECT " + PRODUCT + ")) FROM e", REFUSED},
            {"SELECT x FROM (SELECT (SELECT " + PRODUCT + ") AS x) WHERE FALSE", REFUSED},
            {"SELECT * FROM (SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99)", REFUSED},
            {"SELECT (SELECT " + PRODUCT + " WHERE 1 = 0)", REFUSED},
        });
    }

    @Test
    public void notFoldedWhereNoItemComputesIt() {
        tables();
        engine.execute("CREATE OR REPLACE VIEW v AS SELECT (SELECT " + PRODUCT + ") AS x, 1 AS y");
        assertCells(new String[][] {
            {"SELECT y FROM v", "1"},
            {"SELECT y FROM (SELECT (SELECT " + PRODUCT + ") AS x, 1 AS y)", "1"},
            {"SELECT id FROM p WHERE id = 99 AND id = (SELECT " + PRODUCT + ")", ""},
            {"SELECT id FROM p WHERE id = 99 ORDER BY (SELECT " + PRODUCT + ")", ""},
            {"SELECT 1 FROM e WHERE EXISTS (SELECT 1 FROM p WHERE p.id = (SELECT " + PRODUCT + "))", ""},
            {"SELECT 1 WHERE EXISTS (SELECT " + PRODUCT + ")", "1"},
            {"SELECT IFF(1 = 0, (SELECT " + PRODUCT + "), 1)", "1.000000"},
            {"SELECT (SELECT CASE WHEN 1 = 0 THEN " + PRODUCT + " END) WHERE 1 = 0", ""},
            {"SELECT (SELECT 1 / 0) WHERE 1 = 0", ""},
        });
    }

    @Test
    public void anOperandOfAUnionIsNotFolded() {
        tables();
        assertCells(new String[][] {
            {"SELECT (SELECT " + PRODUCT + ") WHERE 1 = 0 UNION ALL SELECT 1", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION ALL SELECT 1", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION SELECT 1", "1.000000"},
            {"SELECT 1 UNION ALL SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE 1 = 0 UNION ALL SELECT 1", "1.000000"},
            {"SELECT (SELECT " + PRODUCT + ") FROM p WHERE id = 99 UNION ALL SELECT 1 FROM p WHERE id = 99", ""},
            {"SELECT (SELECT " + PRODUCT + ") UNION ALL SELECT 1", REFUSED},
        });
    }
}
