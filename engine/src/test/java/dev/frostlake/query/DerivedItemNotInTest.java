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
 * A NOT IN that is a select item of a derived table is judged as one of the outer query is: refused over a column that
 * stores a NULL, and answering no NULL over one that stores none, a common table expression read through included.
 */
public class DerivedItemNotInTest extends MeasuredCellsTestSupport {

    @Test
    public void theItemIsJudged() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE wn (k INT)");
        engine.execute("INSERT INTO wn VALUES (1), (NULL)");
        assertCells(new String[][] {
            {"SELECT * FROM (SELECT id, k NOT IN (SELECT k FROM nn) AS r FROM o) ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|true"},
            {"SELECT * FROM (SELECT id, k NOT IN (SELECT k FROM wn) AS r FROM o) ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 36"},
            {"WITH c AS (SELECT k FROM nn) SELECT * FROM (SELECT id, o.k NOT IN (SELECT k FROM c) AS r "
                + "FROM o) ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|true"},
            {"WITH c AS (SELECT k FROM wn) SELECT * FROM (SELECT id, o.k NOT IN (SELECT k FROM c) AS r "
                + "FROM o) ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 67"},
            {"SELECT id FROM (SELECT id, k NOT IN (SELECT k FROM wn) AS r FROM o) ORDER BY id",
                "1 ;; 2 ;; 3 ;; 4 ;; 5", ENGINE_ONLY},
        });
    }

    @Test
    public void aCommonTableExpressionIsFollowedToItsTable() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE wn (k INT)");
        engine.execute("INSERT INTO wn VALUES (1), (NULL)");
        assertCells(new String[][] {
            {"WITH c AS (SELECT k FROM nn) SELECT id, k NOT IN (SELECT k FROM c) AS x FROM o ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|true"},
            {"WITH c AS (SELECT * FROM nn) SELECT id, k NOT IN (SELECT k FROM c) AS x FROM o ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|true"},
            {"WITH c (z) AS (SELECT k FROM nn) SELECT id, o.k NOT IN (SELECT z FROM c) FROM o ORDER BY id",
                "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|true"},
        });
    }
}
