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

import dev.frostlake.AnyCorrelatedSubqueries;

import org.junit.jupiter.api.Test;

/**
 * Memberships and quantified comparisons over a query whose own SELECT filters by a QUALIFY, beyond the plain shapes: a
 * correlated ALL is answered though its window runs over rows its filter picks by the outer row; every select of a
 * statement - a subquery's, a derived table's, a common table expression's - is judged as a statement of its own over a
 * FROM of more than one row, a subquery's refusing a positive IN standing as a value too, and one reading the row
 * around it refused at its own SELECT; and a ROW NOT IN planned as an anti-join aware of NULLs - a place reading a
 * column that holds a NULL, an uncorrelated query - over a query whose items carry one name twice is {@code duplicate
 * column name}, wherever it stands. One cell, a correlated ANY, is the engine's own answer; every other cell is
 * live-verified.
 */
@AnyCorrelatedSubqueries
public class QualifiedQuantifiedLeftoverTest extends MeasuredCellsTestSupport {

    private static final String QUALIFIED = "SELECT k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0";

    private static final String DUPLICATE_K = "REFUSED SQL compilation error: | duplicate column name 'K'";

    private void tables() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
        engine.execute("CREATE OR REPLACE TABLE one (k INT)");
        engine.execute("INSERT INTO one VALUES (1)");
    }

    @Test
    public void aCorrelatedAllIsAnswered() {
        tables();
        final String correlated = "SELECT nn.k FROM nn WHERE nn.k > p.id QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0";
        assertCells(new String[][] {
            {"SELECT id, k = ALL (" + correlated + ") FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id, k > ALL (" + correlated + ") FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id FROM p WHERE k = ALL (" + correlated + ") ORDER BY id", "2 ;; 3 ;; 4 ;; 5"},
            {"SELECT id, k = ANY (" + correlated + ") FROM p ORDER BY id", "1|false ;; 2|false ;; "
                + "3|false ;; 4|false ;; 5|false", ENGINE_ONLY},
        });
    }

    @Test
    public void everySelectIsJudgedAsAStatement() {
        tables();
        assertCells(new String[][] {
            {"SELECT id, (SELECT COUNT(*) FROM nn WHERE nn.k IN (" + QUALIFIED + ")) FROM p ORDER BY id",
                unsupportedAt(51)},
            {"SELECT (SELECT COUNT(*) FROM nn WHERE nn.k IN (" + QUALIFIED + "))", unsupportedAt(47)},
            {"SELECT id, (SELECT COUNT(*) FROM nn WHERE nn.k = ALL (" + QUALIFIED + ")) FROM p ORDER BY id",
                unsupportedAt(49)},
            {"SELECT id FROM p WHERE EXISTS (SELECT 1 FROM nn WHERE nn.k IN (" + QUALIFIED + ")) ORDER BY id",
                unsupportedAt(63)},
            {"SELECT * FROM (SELECT k FROM nn WHERE nn.k IN (" + QUALIFIED + ")) ORDER BY 1", unsupportedAt(47)},
            {"WITH c AS (SELECT k FROM nn WHERE nn.k IN (" + QUALIFIED + ")) SELECT * FROM c ORDER BY 1",
                unsupportedAt(43)},
            {"SELECT id FROM p WHERE id > (SELECT COUNT(*) FROM nn WHERE nn.k IN (" + QUALIFIED + ")) ORDER BY id",
                unsupportedAt(68)},
            {"SELECT id, (SELECT MAX(nn.k) FROM nn WHERE nn.k IN (" + QUALIFIED + ")) FROM p ORDER BY id",
                unsupportedAt(52)},
        });
    }

    @Test
    public void aSubqueryRefusesAPositiveInStandingAsAValue() {
        tables();
        assertCells(new String[][] {
            {"SELECT id, (SELECT MAX(nn.k IN (" + QUALIFIED + ")) FROM nn) FROM p ORDER BY id", unsupportedAt(32)},
            {"SELECT id, (SELECT MAX(nn.k = ANY (" + QUALIFIED + ")) FROM nn) FROM p ORDER BY id", unsupportedAt(30)},
            {"SELECT id, (SELECT nn.k IN (" + QUALIFIED + ") FROM nn ORDER BY 1 LIMIT 1) FROM p ORDER BY id",
                unsupportedAt(28)},
            {"SELECT * FROM (SELECT k IN (" + QUALIFIED + ") x FROM p) ORDER BY 1",
                "false ;; false ;; true ;; true ;; null"},
        });
    }

    @Test
    public void aFromOfOneRowSparesTheSelect() {
        tables();
        assertCells(new String[][] {
            {"SELECT (SELECT COUNT(*) FROM one WHERE one.k IN (" + QUALIFIED + "))", "1"},
            {"SELECT id, (SELECT COUNT(*) FROM one WHERE one.k IN (" + QUALIFIED + ")) FROM p ORDER BY id",
                "1|1 ;; 2|1 ;; 3|1 ;; 4|1 ;; 5|1"},
            {"SELECT * FROM (SELECT k FROM one WHERE one.k IN (" + QUALIFIED + "))", "1"},
        });
    }

    @Test
    public void aCorrelatedSubqueryIsRefusedAtItsSelect() {
        tables();
        assertAnswer(unsupportedAt(12),
            "SELECT id, (SELECT COUNT(*) FROM nn WHERE nn.k > p.id AND nn.k IN (" + QUALIFIED + ")) FROM p ORDER BY id");
    }

    @Test
    public void aRowNotInOverDuplicateNamesIsRefusedForTheName() {
        tables();
        assertCells(new String[][] {
            {"SELECT id, (k, id) NOT IN (SELECT k, k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p"
                + " ORDER BY id", DUPLICATE_K},
            {"SELECT id, (k, id) NOT IN (SELECT k, k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p"
                + " WHERE 1 = 0", DUPLICATE_K},
            {"SELECT id, (k, id) NOT IN (SELECT k, k FROM nn) FROM p ORDER BY id", DUPLICATE_K},
            {"SELECT id FROM p WHERE (k, id) NOT IN (SELECT k, k FROM nn) ORDER BY id", DUPLICATE_K},
            {"SELECT id, (k, id) NOT IN (SELECT 1, 1) FROM p ORDER BY id",
                "REFUSED SQL compilation error: | duplicate column name '1'"},
            {"SELECT id, (k, id) NOT IN (SELECT nn.k, w3.k FROM nn, w3) FROM p ORDER BY id", DUPLICATE_K},
            {"SELECT id, (k, id) NOT IN (SELECT k, k AS k2 FROM nn) FROM p ORDER BY id",
                "1|true ;; 2|true ;; 3|true ;; 4|true ;; 5|false"},
            {"SELECT id, (k, id) IN (SELECT k, k FROM nn) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, (k, id) = ANY (SELECT k, k FROM nn) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, (k, id) IN (SELECT k, k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0) FROM p"
                + " ORDER BY id", unsupportedAt(23)},
            {"SELECT id, (k, id) NOT IN (SELECT k, k FROM nn WHERE p.id > 0) FROM p ORDER BY id", DUPLICATE_K},
            {"SELECT id, (k, NULL) NOT IN (SELECT k, k FROM nn) FROM p ORDER BY id", DUPLICATE_K},
            {"SELECT id, (k, id) NOT IN (SELECT 1 AS a, 1 AS a) FROM p ORDER BY id",
                "REFUSED SQL compilation error: | duplicate column name 'A'"},
        });
    }

    @Test
    public void aRowNotInNeedingNoNullAwarePlanIsAnswered() {
        tables();
        assertCells(new String[][] {
            {"SELECT id FROM p WHERE (NULL, 1) NOT IN (SELECT 1, 1) ORDER BY id", "1 ;; 2 ;; 3 ;; 4 ;; 5"},
            {"SELECT id FROM p WHERE (1, 1) NOT IN (SELECT 1, 1) ORDER BY id", ""},
            {"SELECT id, (id, id) NOT IN (SELECT 1, 1) FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id, (id, id) NOT IN (SELECT k, k FROM nn) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id, (1, 2) NOT IN (SELECT k, k FROM nn) FROM p ORDER BY id",
                "1|true ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id, (k, id) NOT IN (SELECT k, k FROM nn WHERE nn.k = p.k) FROM p ORDER BY id",
                "1|true ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
            {"SELECT id, (k, id) NOT IN (SELECT k, k FROM nn WHERE nn.k > p.id) FROM p ORDER BY id",
                "1|true ;; 2|true ;; 3|true ;; 4|true ;; 5|true"},
        });
    }
}
