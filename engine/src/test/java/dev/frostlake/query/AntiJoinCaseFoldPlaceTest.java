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
 * A NOT IN the account cannot evaluate as a value inside a CASE is placed at the last anti-join the CASE holds, though
 * that one alone is answered; and a CASE or a conditional call whose every result settles to one value folds away
 * before its uncorrelated NOT IN condition is judged, wherever it stands. An EXISTS reading the outer row in such a
 * conditional is computed for each row. The cells asserted as the engine's answer are its own; every other cell is
 * live-verified.
 */
@AnyCorrelatedSubqueries
public class AntiJoinCaseFoldPlaceTest extends MeasuredCellsTestSupport {

    private void tables() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
    }

    @Test
    public void aCaseIsPlacedAtItsLastAntiJoin() {
        tables();
        assertCells(new String[][] {
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 WHEN k NOT IN (SELECT k FROM w3"
                + " WHERE p.id > 1) THEN 0 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(86)},
            {"SELECT id, CASE WHEN NOT (k NOT IN (SELECT k FROM w3 WHERE p.id > 0)) THEN 0 WHEN NOT (k NOT IN"
                + " (SELECT k FROM w3 WHERE p.id > 1)) THEN 1 ELSE 9 END FROM p ORDER BY id",
                unsupportedAt(97)},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 1) THEN 1 ELSE 9 END FROM p ORDER BY id",
                "1|1 ;; 2|9 ;; 3|9 ;; 4|9 ;; 5|9"},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3 WHERE p.id > 0) THEN 1 WHEN id = 2 THEN 0 ELSE 9 END"
                + " FROM p ORDER BY id",
                unsupportedAt(31)},
        });
    }

    @Test
    public void aConditionalOfOneValueFoldsAway() {
        tables();
        final String c = "k NOT IN (SELECT k FROM w3)";
        final String ones = "1|1 ;; 2|1 ;; 3|1 ;; 4|1 ;; 5|1";
        final String all = "1 ;; 2 ;; 3 ;; 4 ;; 5";
        assertCells(new String[][] {
            {"SELECT id FROM p WHERE IFF(" + c + ", FALSE, FALSE) ORDER BY id", ""},
            {"SELECT id, IFF(" + c + ", 1, 1) FROM p ORDER BY id", ones},
            {"SELECT id FROM p WHERE IFF(" + c + ", 1, 1) = 1 ORDER BY id", all},
            {"SELECT id FROM p WHERE CASE WHEN " + c + " THEN TRUE ELSE TRUE END ORDER BY id", all},
            {"SELECT id FROM p WHERE IFF(" + c + ", TRUE, 1 = 1) ORDER BY id", all},
            {"SELECT id FROM p WHERE IFF(" + c + ", id > 0, id > 0) ORDER BY id", all},
            {"SELECT id FROM p WHERE IFF(" + c + ", NULL, NULL) ORDER BY id", ""},
            {"SELECT id FROM p WHERE IFF(" + c + ", 'a', 'a') = 'a' ORDER BY id", all},
            {"SELECT id FROM p WHERE NOT IFF(" + c + ", FALSE, FALSE) ORDER BY id", all},
            {"SELECT id FROM p WHERE IFF(" + c + ", TRUE, TRUE) OR id > 3 ORDER BY id", all},
            {"SELECT id, IFF(" + c + ", 1, 1.0) FROM p ORDER BY id", ones},
            {"SELECT id, IFF(" + c + ", 1 + 1, 2) FROM p ORDER BY id", "1|2 ;; 2|2 ;; 3|2 ;; 4|2 ;; 5|2"},
            {"SELECT id, CASE WHEN " + c + " THEN 1 ELSE 1 END FROM p ORDER BY id", ones},
            {"SELECT id, CASE WHEN id > 9 THEN 2 WHEN " + c + " THEN 1 ELSE 1 END FROM p ORDER BY id", ones},
            {"SELECT id, CASE WHEN " + c + " THEN 1 WHEN id > 2 THEN 1 ELSE 1 END FROM p ORDER BY id", ones},
            {"SELECT id, CASE " + c + " WHEN TRUE THEN 1 ELSE 1 END FROM p ORDER BY id", ones},
            {"SELECT id, NVL2(" + c + ", 1, 1) FROM p ORDER BY id", ones},
            {"SELECT id, IFF(NOT (" + c + "), 1, 1) FROM p ORDER BY id", ones},
            {"SELECT id, IFF(id > 0 AND " + c + ", 1, 1) FROM p ORDER BY id", ones},
            {"SELECT id, IFF(k <> ALL (SELECT k FROM w3), 1, 1) FROM p ORDER BY id", ones},
            {"SELECT id FROM p ORDER BY IFF(" + c + ", 1, 1), id", all},
            {"SELECT id, IFF(" + c + ", NULL, NULL) FROM p ORDER BY id",
                "1|null ;; 2|null ;; 3|null ;; 4|null ;; 5|null"},
        });
    }

    @Test
    public void aConditionalOfSeveralValuesIsJudged() {
        tables();
        final String c = "k NOT IN (SELECT k FROM w3)";
        assertCells(new String[][] {
            {"SELECT id FROM p WHERE IFF(" + c + ", TRUE, FALSE) ORDER BY id", unsupportedAt(37)},
            {"SELECT id FROM p WHERE COALESCE(" + c + ", TRUE) ORDER BY id", unsupportedAt(42)},
            {"SELECT id, IFF(" + c + ", id, id) FROM p ORDER BY id", unsupportedAt(25)},
            {"SELECT id, IFF(" + c + ", k, k) FROM p ORDER BY id", unsupportedAt(25)},
            {"SELECT id, IFF(" + c + ", 'a', 'A') FROM p ORDER BY id", unsupportedAt(25)},
            {"SELECT id, CASE WHEN " + c + " THEN 1 END FROM p ORDER BY id", unsupportedAt(31)},
            {"SELECT id, CASE WHEN " + c + " THEN 1 WHEN id > 2 THEN 1 END FROM p ORDER BY id", unsupportedAt(31)},
            {"SELECT id, IFF(k NOT IN (SELECT k FROM w3 WHERE p.id > 0), 1, 1) FROM p ORDER BY id",
                unsupportedAt(25)},
            {"SELECT id, IFF(" + c + ", 1, 1) + IFF(" + c + ", 1, 2) FROM p ORDER BY id", unsupportedAt(66)},
        });
    }

    @Test
    public void anIffTrueEitherWayFoldsAway() {
        tables();
        assertCells(new String[][] {
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), TRUE, TRUE) ORDER BY id",
                "1 ;; 2 ;; 3 ;; 4 ;; 5"},
            {"SELECT id FROM p GROUP BY id, k HAVING IFF(k NOT IN (SELECT k FROM w3), TRUE, TRUE) ORDER BY id",
                "1 ;; 2 ;; 3 ;; 4 ;; 5"},
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), TRUE, TRUE) GROUP BY id, k HAVING IFF(k NOT IN"
                + " (SELECT k FROM w3), TRUE, TRUE) ORDER BY id",
                "1 ;; 2 ;; 3 ;; 4 ;; 5"},
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), TRUE, TRUE) AND IFF(k NOT IN (SELECT k FROM w3),"
                + " TRUE, TRUE) ORDER BY id",
                "1 ;; 2 ;; 3 ;; 4 ;; 5"},
            {"SELECT id, CASE WHEN k NOT IN (SELECT k FROM w3) THEN 1 ELSE 9 END FROM p WHERE IFF(k NOT IN (SELECT k"
                + " FROM w3), TRUE, TRUE) ORDER BY id",
                unsupportedAt(31)},
            {"SELECT id FROM p WHERE IFF(k NOT IN (SELECT k FROM w3), TRUE, TRUE) ORDER BY IFF(k NOT IN (SELECT k FROM"
                + " w3), 1, 2), id",
                unsupportedAt(91)},
        });
    }

    @Test
    public void aSettledConditionalOverAnExistsReadingTheOuterRowIsAnswered() {
        tables();
        engine.execute("CREATE OR REPLACE TABLE i (k INT, v INT)");
        engine.execute("INSERT INTO i VALUES (1, 10), (NULL, 20)");
        engine.execute("CREATE OR REPLACE TABLE tm (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO tm VALUES (1, 1, TRUE, 'x'), (NULL, 1, FALSE, 'y'), (2, 1, NULL, 'z')");
        final String n = "EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)";
        final String ones = "1|1 ;; 1|1 ;; 1|1";
        assertCells(new String[][] {
            {"SELECT a, IFF(" + n + ", 1, 1) FROM tm ORDER BY a", "1|1 ;; 1|1 ;; 1|1", ENGINE_ONLY},
            {"SELECT a, CASE WHEN " + n + " THEN TRUE ELSE TRUE END FROM tm ORDER BY a",
                "1|true ;; 1|true ;; 1|true", ENGINE_ONLY},
            {"SELECT a FROM tm WHERE IFF(" + n + ", TRUE, TRUE) ORDER BY a", "1 ;; 1 ;; 1", ENGINE_ONLY},
            {"SELECT a, NVL2(" + n + ", 1, 1) FROM tm ORDER BY a", "1|1 ;; 1|1 ;; 1|1", ENGINE_ONLY},
            {"SELECT a, IFF(EXISTS (SELECT 1 FROM i WHERE i.k = 5), 1, 1) FROM tm ORDER BY a", ones},
            {"SELECT a, CASE " + n + " WHEN TRUE THEN 1 ELSE 1 END FROM tm ORDER BY a", ones},
            {"SELECT a FROM tm WHERE CASE " + n + " WHEN TRUE THEN TRUE ELSE TRUE END ORDER BY a", "1 ;; 1 ;; 1"},
            {"SELECT a, CASE " + n + " WHEN FALSE THEN 1 WHEN TRUE THEN 1 ELSE 1 END FROM tm ORDER BY a", ones},
            {"SELECT a, CASE " + n + " WHEN TRUE THEN 1 ELSE 2 END FROM tm ORDER BY a",
                "1|2 ;; 1|1 ;; 1|2", ENGINE_ONLY},
            {"SELECT a, CASE " + n + " WHEN TRUE THEN 1 END FROM tm ORDER BY a", "1|null ;; 1|1 ;; "
                + "1|null", ENGINE_ONLY},
            {"SELECT a, CASE a WHEN 1 THEN 1 WHEN (SELECT MAX(k) FROM i WHERE tm.k IS NULL) THEN 1 ELSE 1 END FROM tm"
                + " ORDER BY a",
                ones},
            {"SELECT id, CASE k NOT IN (SELECT k FROM w3 WHERE p.id > 0) WHEN TRUE THEN 1 ELSE 1 END FROM p ORDER BY id",
                "1|1 ;; 2|1 ;; 3|1 ;; 4|1 ;; 5|1"},
        });
    }
}
