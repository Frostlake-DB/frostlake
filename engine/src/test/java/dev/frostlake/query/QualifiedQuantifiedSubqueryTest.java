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
 * A membership or a quantified comparison over a query whose own SELECT filters by a QUALIFY, uncorrelated and not
 * proven to read no row, with no LIMIT or FETCH, is "Unsupported subquery type cannot be evaluated" over a FROM of more
 * than one row and a subject that reads a column: placed at the quantifier, or at the query's SELECT for an IN or a
 * NOT IN. Any form is refused in a WHERE, a join's ON or a HAVING; as a value every form but a positive IN or
 * {@code = ANY} of one value. Every answer is live-verified.
 */
public class QualifiedQuantifiedSubqueryTest extends MeasuredCellsTestSupport {

    private static final String QUALIFIED = "SELECT k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0";

    private void tables() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE one (k INT)");
        engine.execute("INSERT INTO one VALUES (1)");
        engine.execute("CREATE OR REPLACE TABLE e (k INT)");
    }

    @Test
    public void refusedAsAValue() {
        tables();
        assertCells(new String[][] {
            {"SELECT id, k = ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k <> ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(16)},
            {"SELECT id, k != ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(16)},
            {"SELECT id, k NOT IN (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(21)},
            {"SELECT id, k > ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k >= ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(16)},
            {"SELECT id, k < ANY (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k <> ANY (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(16)},
            {"SELECT id, k > SOME (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, (k, id) IN (SELECT k, k AS k2 FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p "
                + "ORDER BY id", unsupportedAt(23)},
            {"SELECT id, id + k = ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(20)},
            {"SELECT id, ABS(k) = ALL (" + QUALIFIED + ") FROM p ORDER BY id", unsupportedAt(20)},
            {"SELECT id, CASE WHEN k = ALL (" + QUALIFIED + ") THEN 1 END FROM p ORDER BY id", unsupportedAt(25)},
            {"SELECT id, k = ALL (SELECT k FROM nn GROUP BY k QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p "
                + "ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k = ALL (" + QUALIFIED + " ORDER BY k) FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k = ALL ((" + QUALIFIED + ")) FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k = ALL (SELECT k FROM (SELECT k FROM nn) QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) "
                + "FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k = ALL (WITH c AS (SELECT k FROM nn) SELECT k FROM c QUALIFY ROW_NUMBER() OVER (ORDER BY "
                + "k) > 0) FROM p ORDER BY id", unsupportedAt(15)},
            {"SELECT id, k = ALL (SELECT k FROM one QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p ORDER BY id",
                unsupportedAt(15)},
            {"SELECT id, k = ALL (" + QUALIFIED + ") FROM p WHERE 1 = 0", unsupportedAt(15)},
        });
    }

    @Test
    public void refusedAsAFilter() {
        tables();
        assertCells(new String[][] {
            {"SELECT id FROM p WHERE k = ALL (" + QUALIFIED + ") ORDER BY id", unsupportedAt(27)},
            {"SELECT id FROM p WHERE k NOT IN (" + QUALIFIED + ") ORDER BY id", unsupportedAt(33)},
            {"SELECT id FROM p WHERE k <> ALL (" + QUALIFIED + ") ORDER BY id", unsupportedAt(28)},
            {"SELECT COUNT(*) FROM p WHERE k = ANY (" + QUALIFIED + ")", unsupportedAt(33)},
            {"SELECT COUNT(*) FROM p WHERE k IN (" + QUALIFIED + ")", unsupportedAt(35)},
            {"SELECT COUNT(*) FROM p WHERE k < ALL (" + QUALIFIED + ")", unsupportedAt(33)},
            {"SELECT COUNT(*) FROM p WHERE NOT (k IN (" + QUALIFIED + "))", unsupportedAt(40)},
            {"SELECT COUNT(*) FROM p WHERE k IN (" + QUALIFIED + ") OR id = 1", unsupportedAt(35)},
            {"SELECT COUNT(*) FROM p WHERE k = ANY (" + QUALIFIED + ") AND id > 0", unsupportedAt(33)},
            {"SELECT COUNT(*) FROM p GROUP BY k HAVING k = ALL (" + QUALIFIED + ")", unsupportedAt(45)},
            {"SELECT p.id FROM p JOIN one ON p.k IN (" + QUALIFIED + ") ORDER BY 1", unsupportedAt(39)},
        });
    }

    @Test
    public void answered() {
        tables();
        assertCells(new String[][] {
            {"SELECT id, k IN (" + QUALIFIED + ") FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|true ;; 4|false ;; 5|null"},
            {"SELECT id, k = ANY (" + QUALIFIED + ") FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|true ;; 4|false ;; 5|null"},
            {"SELECT id, k = SOME (" + QUALIFIED + ") FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|true ;; 4|false ;; 5|null"},
            {"SELECT id, NOT (k = ANY (" + QUALIFIED + ")) FROM p ORDER BY id",
                "1|true ;; 2|false ;; 3|false ;; 4|true ;; 5|null"},
            {"SELECT id, NOT (k IN (" + QUALIFIED + ")) FROM p ORDER BY id",
                "1|true ;; 2|false ;; 3|false ;; 4|true ;; 5|null"},
            {"SELECT id, k = ALL (SELECT k FROM (" + QUALIFIED + ")) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k = ALL (" + QUALIFIED + " LIMIT 5) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k = ALL (" + QUALIFIED + " FETCH FIRST 5 ROWS ONLY) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k = ALL (" + QUALIFIED + " UNION ALL " + QUALIFIED + ") FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k = ALL (SELECT k FROM e QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p ORDER BY id",
                "1|true ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id, 1 = ALL (" + QUALIFIED + ") FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT COUNT(*) FROM p WHERE 1 IN (" + QUALIFIED + ")", "5"},
            {"SELECT COUNT(*) FROM p WHERE k IN (" + QUALIFIED + " LIMIT 5)", "2"},
            {"SELECT COUNT(*) FROM p WHERE EXISTS (" + QUALIFIED + ")", "5"},
            {"SELECT 1 = ALL (" + QUALIFIED + ")", "false"},
            {"SELECT 1 WHERE 1 = ALL (" + QUALIFIED + ")", ""},
            {"SELECT (SELECT 5 = ALL (" + QUALIFIED + "))", "false"},
            {"SELECT k = ALL (" + QUALIFIED + ") FROM one", "false"},
            {"SELECT k IN (" + QUALIFIED + ") FROM one", "true"},
            {"SELECT COUNT(*) FROM one WHERE k = ALL (" + QUALIFIED + ")", "0"},
            {"SELECT COUNT(*) FROM one WHERE k IN (" + QUALIFIED + ")", "1"},
            {"SELECT k = ALL (" + QUALIFIED + ") FROM e", ""},
            {"SELECT COUNT(*) FROM e WHERE k IN (" + QUALIFIED + ")", "0"},
        });
    }
}
