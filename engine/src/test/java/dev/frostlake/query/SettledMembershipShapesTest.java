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
 * A membership or an ALL whose correlation, filter or NULLs the stored values settle: ranges of a FLOAT, a DATE and a
 * text column, an outer column compared with itself, a NULL test of a NULL test, a product with zero, and ALL over a
 * union.
 */
public class SettledMembershipShapesTest extends MeasuredCellsTestSupport {

    @Test
    public void rangesOfFloatDateAndTextColumns() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT, f FLOAT, d DATE, val INT)");
        engine.execute("INSERT INTO i VALUES (1, 1.0, '2020-01-01', 10), (2, 2.0, '2020-01-02', 20), (2, 2.5, "
                     + "'2020-01-03', 21), (NULL, NULL, NULL, 30), (3, 3.0, '2020-01-05', NULL)");
        engine.execute("CREATE OR REPLACE TABLE wn (k INT)");
        engine.execute("INSERT INTO wn VALUES (1), (NULL)");
        engine.execute("CREATE OR REPLACE TABLE ps (id INT, s VARCHAR, d DATE)");
        engine.execute("INSERT INTO ps VALUES (1, 'a', '2020-01-01'), (2, 'b', '2020-01-05')");
        assertCells(new String[][] {
            {"SELECT id FROM o WHERE o.k IN (SELECT o.k FROM i WHERE i.f > 100) ORDER BY id", ""},
            {"SELECT id FROM o WHERE o.k IN (SELECT o.k FROM i WHERE i.d > '2030-01-01') ORDER BY id", ""},
            {"SELECT id FROM o WHERE o.k IN (SELECT o.k FROM i WHERE i.f = 2.7) ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 31", ENGINE_ONLY},
            {"SELECT id, IFF(s > 'z', 1, NULL) <> ALL (SELECT k FROM wn) FROM ps ORDER BY id", "1|null ;; 2|null"},
            {"SELECT id, IFF(d > '2021-01-01'::DATE, 1, NULL) <> ALL (SELECT k FROM wn) FROM ps ORDER BY "
                + "id",
                "1|null ;; 2|null"},
        });
    }

    @Test
    public void anOuterColumnComparedWithItself() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE an (k INT)");
        engine.execute("INSERT INTO an VALUES (NULL), (NULL)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
        assertCells(new String[][] {
            {"SELECT id, k = ALL (SELECT k FROM nn WHERE p.id = p.id) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|null"},
            {"SELECT id, k IN (SELECT k FROM an WHERE p.id = p.id) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k = ANY (SELECT k FROM an WHERE p.id = p.id) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k NOT IN (SELECT k FROM an WHERE p.id = p.id) FROM p ORDER BY id",
                "1|null ;; 2|null ;; 3|null ;; 4|null ;; 5|null"},
            {"SELECT id, k NOT IN (SELECT k FROM w3 WHERE p.id = p.id) FROM p ORDER BY id",
                "1|null ;; 2|false ;; 3|false ;; 4|null ;; 5|null"},
            {"SELECT id, k IN (SELECT k FROM w3 WHERE p.id = p.id) FROM p ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 17"},
            {"SELECT id, k = ANY (SELECT k FROM w3 WHERE p.id = p.id) FROM p ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 15"},
            {"SELECT id, EXISTS (SELECT 1 FROM w3 WHERE p.id = p.id) FROM p ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 11"},
            {"SELECT id, EXISTS (SELECT 1 FROM an WHERE p.id = p.id) FROM p ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 11"},
        });
    }

    @Test
    public void settledConditionsAndItems() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT, f FLOAT, d DATE, val INT)");
        engine.execute("INSERT INTO i VALUES (1, 1.0, '2020-01-01', 10), (2, 2.0, '2020-01-02', 20), (2, 2.5, "
                     + "'2020-01-03', 21), (NULL, NULL, NULL, 30), (3, 3.0, '2020-01-05', NULL)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
        assertCells(new String[][] {
            {"SELECT id, k IN (SELECT k FROM i WHERE (o.k IS NULL) IS NOT NULL) FROM o ORDER BY id",
                "1|true ;; 2|true ;; 3|null ;; 4|true ;; 5|null"},
            {"SELECT id, k IN (SELECT k + p.id * 0 FROM w3) FROM p ORDER BY id",
                "1|null ;; 2|true ;; 3|true ;; 4|null ;; 5|null"},
        });
    }

    @Test
    public void allOverAUnionAndOverASettledIff() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        assertCells(new String[][] {
            {"SELECT id, k = ALL (SELECT 1 UNION ALL SELECT 1) FROM p ORDER BY id",
                "1|false ;; 2|true ;; 3|false ;; 4|false ;; 5|false"},
            {"SELECT id, k = ALL (SELECT k FROM nn UNION ALL SELECT 1::INT) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|null"},
            {"SELECT id, k = ALL (SELECT IFF(k > 0, k, NULL) FROM nn) FROM p ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|false"},
        });
    }

    @Test
    public void oneTextConstantIsOneValue() {
        engine.execute("CREATE OR REPLACE TABLE pt (id INT, k VARCHAR)");
        engine.execute("INSERT INTO pt VALUES (1, 'a'), (2, NULL)");
        assertCells(new String[][] {
            {"SELECT id, k < ALL (SELECT 'z') FROM pt ORDER BY id", "1|true ;; 2|null"},
        });
    }

    @Test
    public void anIffOfRandomResultsIsNeverNull() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), RANDOM(), RANDOM()) IS NOT NULL", "5"},
        });
    }
}
