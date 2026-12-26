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
 * A NOT IN that is a select item follows the column its query reads to the table that stores it, through a view, a
 * star item and a derived table's column alias list: a table holding no NULL is answered, and answers no NULL.
 */
public class NotInOverSettledSourcesTest extends MeasuredCellsTestSupport {

    private static final String ANSWERED = "1|false ;; 2|false ;; 3|false ;; 4|false ;; 5|true";

    @Test
    public void theColumnIsFollowedToItsTable() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE VIEW vs AS SELECT k FROM nn");
        assertCells(new String[][] {
            {"SELECT id, o.k NOT IN (SELECT k FROM nn) FROM o ORDER BY id", ANSWERED},
            {"SELECT id, o.k NOT IN (SELECT k FROM vs) FROM o ORDER BY id", ANSWERED},
            {"SELECT id, o.k NOT IN (SELECT k FROM (SELECT * FROM nn)) FROM o ORDER BY id", ANSWERED},
            {"SELECT id, o.k NOT IN (SELECT z FROM (SELECT k FROM nn) AS c (z)) FROM o ORDER BY id", ANSWERED},
        });
    }
}
