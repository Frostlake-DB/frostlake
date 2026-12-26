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
 * Where a query is refused that holds several anti-joins the account cannot evaluate, one of them inside a CASE or a
 * conditional call: of the refused ones the last is placed, in the order the plan reads the clauses — the WHERE, the
 * HAVING, the ORDER BY, then the select list — so two NOT IN conditions of one CASE are placed at the second,
 * whether it stands directly as a WHEN condition or under a NOT, and a select list's beside a WHERE's at the select
 * list's. Every cell is live-verified.
 */
public class ConditionalAntiJoinPlaceTest extends MeasuredCellsTestSupport {

    @Test
    public void theLastRefusedAntiJoinIsPlaced() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
        assertCells(new String[][] {
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 WHEN NOT (k NOT"
                + " IN (SELECT k FROM w3 WHERE p.id > 0)) THEN 0 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(91)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id BETWEEN 1 AND 3) THEN 1 WHEN"
                + " NOT (k NOT IN (SELECT k FROM w3 WHERE p.id BETWEEN 1 AND 3)) THEN 0 ELSE 9 END FROM p"
                + " ORDER BY id",
                "1|9 ;; 2|0 ;; 3|0 ;; 4|1 ;; 5|1"},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 ELSE 9 END FROM"
                + " p ORDER BY id",
                unsupportedAt(31)},
            {"SELECT id, CASE WHEN NOT (k NOT IN (SELECT k FROM w3 WHERE p.id > 0)) THEN 0 ELSE 9 END"
                + " FROM p ORDER BY id",
                unsupportedAt(36)},
            {"SELECT id, CASE WHEN NOT (k NOT IN (SELECT k FROM w3 WHERE p.id > 0)) THEN 0 WHEN k NOT"
                + " IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(92)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) OR id = 2 THEN 1 WHEN"
                + " NOT (k NOT IN (SELECT k FROM w3 WHERE p.id > 0)) THEN 0 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(101)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 WHEN NOT (k NOT IN (SELECT k"
                + " FROM w3)) THEN 0 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(76)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 WHEN (k NOT IN"
                + " (SELECT k FROM w3 WHERE p.id > 0)) IS NULL THEN 0 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(87)},
            {"SELECT id, k NOT IN (SELECT k FROM w3), k NOT IN (SELECT k FROM w3) FROM p ORDER BY id",
                unsupportedAt(50)},
            {"SELECT id, k NOT IN (SELECT k FROM w3) AND k NOT IN (SELECT k FROM w3) FROM p ORDER BY"
                + " id",
                unsupportedAt(53)},
            {"SELECT id, IFF(k NOT IN (SELECT k FROM w3), 1, IFF(k NOT IN (SELECT k FROM w3), 2, 3))"
                + " FROM p ORDER BY id",
                unsupportedAt(61)},
            {"SELECT id FROM p WHERE CASE WHEN k NOT IN (SELECT k FROM w3) THEN TRUE WHEN k NOT IN"
                + " (SELECT k FROM w3) THEN FALSE END ORDER BY id",
                unsupportedAt(86)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END, CASE WHEN k NOT IN"
                + " (SELECT k FROM w3) THEN 1 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(88)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN k NOT IN (SELECT k FROM w3) ELSE"
                + " 9 END FROM p ORDER BY id",
                unsupportedAt(64)},
            {"SELECT id, CASE k NOT IN (SELECT k FROM w3) WHEN TRUE THEN 1 WHEN k NOT IN (SELECT k"
                + " FROM w3) THEN 2 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(76)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 WHEN k NOT IN (SELECT k FROM"
                + " w3) THEN 2 WHEN k NOT IN (SELECT k FROM w3) THEN 3 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(111)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 END + CASE WHEN k NOT IN"
                + " (SELECT k FROM w3) THEN 1 END FROM p ORDER BY id",
                unsupportedAt(82)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 WHEN k <> ALL (SELECT k FROM"
                + " w3) THEN 2 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(66)},
            {"SELECT id, CASE WHEN k <> ALL (SELECT k FROM w3) THEN 1 WHEN k NOT IN (SELECT k FROM"
                + " w3) THEN 2 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(71)},
            {"SELECT id, k NOT IN (SELECT k FROM w3), CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1"
                + " ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(60)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END, k NOT IN (SELECT k"
                + " FROM w3) FROM p ORDER BY id",
                unsupportedAt(78)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END FROM p WHERE (k NOT"
                + " IN (SELECT k FROM w3)) IS NOT NULL ORDER BY id",
                unsupportedAt(31)},
            {"SELECT id FROM p WHERE (k NOT IN (SELECT k FROM w3)) IS NOT NULL ORDER BY CASE WHEN k"
                + " NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END, id",
                unsupportedAt(94)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END FROM p ORDER BY"
                + " IFF(k NOT IN (SELECT k FROM w3), 1, 2), id",
                unsupportedAt(31)},
            {"SELECT id, IFF(k NOT IN (SELECT k FROM w3), 1, 2), IFF(k NOT IN (SELECT k FROM w3 WHERE"
                + " k > 5), 1, 2) FROM p ORDER BY id",
                unsupportedAt(25)},
            {"SELECT id, IFF(k NOT IN (SELECT k FROM w3 WHERE k > 5), 1, 2), IFF(k NOT IN (SELECT k"
                + " FROM w3), 1, 2) FROM p ORDER BY id",
                unsupportedAt(77)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END FROM p WHERE IFF(k"
                + " NOT IN (SELECT k FROM w3), 1, 2) = 1 ORDER BY id",
                unsupportedAt(31)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END FROM p GROUP BY id,"
                + " k HAVING IFF(k NOT IN (SELECT k FROM w3), 1, 2) = 1 ORDER BY id",
                unsupportedAt(31)},
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), 1, 2) = 1 GROUP BY id, k HAVING"
                + " IFF(k NOT IN (SELECT k FROM w3), 1, 2) = 1 ORDER BY id",
                unsupportedAt(102)},
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), 1, 2) = 1 ORDER BY IFF(k NOT IN"
                + " (SELECT k FROM w3), 1, 2), id",
                unsupportedAt(89)},
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), 1, 2) = 1 AND IFF(k NOT IN"
                + " (SELECT k FROM w3), 1, 2) = 1 ORDER BY id",
                unsupportedAt(84)},
            {"SELECT id, IFF(k NOT IN (SELECT k FROM w3), 1, 2) AS a, IFF(k NOT IN (SELECT k FROM"
                + " w3), 1, 2) AS b FROM p ORDER BY id",
                unsupportedAt(70)},
        });
    }
}
