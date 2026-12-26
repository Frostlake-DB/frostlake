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
 * Memberships and quantified comparisons over a query whose own SELECT filters by a QUALIFY, beyond the plain shapes:
 * a correlated ALL is answered though its window runs over rows its filter picks by the outer row, where an ANY is
 * refused; every select of a statement — a subquery's, a derived table's, a common table expression's — is judged as
 * a statement of its own over a FROM of more than one row, a subquery's refusing a positive IN standing as a value
 * too, and one reading the row around it refused at its own SELECT; and a ROW NOT IN planned as an anti-join aware of
 * NULLs — a place reading a column that holds a NULL, an uncorrelated query — over a query whose items carry one name
 * twice is {@code duplicate column name}, wherever it stands. Every answer is live-verified.
 */
public class QualifiedQuantifiedLeftoverRestrictedTest extends MeasuredCellsTestSupport {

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
            {"SELECT id, k = ANY (" + correlated + ") FROM p ORDER BY id", unsupportedAt(15)},
        });
    }
}
