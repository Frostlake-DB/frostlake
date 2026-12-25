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
 * An anti-join the account cannot evaluate inside a CASE is placed at the last anti-join the CASE holds, though that
 * one alone is answered; and a CASE or a conditional call whose every result settles to one value folds away before its
 * uncorrelated NOT IN condition is judged, wherever it stands. A subquery reading the outer row is judged still, but
 * for one a simple CASE holds, which folds whole. Every cell is live-verified.
 */
public class AntiJoinCaseFoldPlaceRestrictedTest extends MeasuredCellsTestSupport {

    private void tables() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE w3 (k INT)");
        engine.execute("INSERT INTO w3 VALUES (1), (2), (NULL)");
    }

    @Test
    public void aSettledConditionalStillJudgesWhatReadsTheOuterRow() {
        tables();
        engine.execute("CREATE OR REPLACE TABLE i (k INT, v INT)");
        engine.execute("INSERT INTO i VALUES (1, 10), (NULL, 20)");
        engine.execute("CREATE OR REPLACE TABLE tm (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO tm VALUES (1, 1, TRUE, 'x'), (NULL, 1, FALSE, 'y'), (2, 1, NULL, 'z')");
        final String n = "EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)";
        final String ones = "1|1 ;; 1|1 ;; 1|1";
        assertCells(new String[][] {
            {"SELECT a, IFF(" + n + ", 1, 1) FROM tm ORDER BY a", unsupportedAt(14)},
            {"SELECT a, CASE WHEN " + n + " THEN TRUE ELSE TRUE END FROM tm ORDER BY a", unsupportedAt(20)},
            {"SELECT a FROM tm WHERE IFF(" + n + ", TRUE, TRUE) ORDER BY a", unsupportedAt(27)},
            {"SELECT a, NVL2(" + n + ", 1, 1) FROM tm ORDER BY a", unsupportedAt(15)},
            {"SELECT a, IFF(EXISTS (SELECT 1 FROM i WHERE i.k = 5), 1, 1) FROM tm ORDER BY a", ones},
            {"SELECT a, CASE " + n + " WHEN TRUE THEN 1 ELSE 1 END FROM tm ORDER BY a", ones},
            {"SELECT a FROM tm WHERE CASE " + n + " WHEN TRUE THEN TRUE ELSE TRUE END ORDER BY a", "1 ;; 1 ;; 1"},
            {"SELECT a, CASE " + n + " WHEN FALSE THEN 1 WHEN TRUE THEN 1 ELSE 1 END FROM tm ORDER BY a", ones},
            {"SELECT a, CASE " + n + " WHEN TRUE THEN 1 ELSE 2 END FROM tm ORDER BY a", unsupportedAt(15)},
            {"SELECT a, CASE " + n + " WHEN TRUE THEN 1 END FROM tm ORDER BY a", unsupportedAt(15)},
            {"SELECT a, CASE a WHEN 1 THEN 1 WHEN (SELECT MAX(k) FROM i WHERE tm.k IS NULL) THEN 1 ELSE 1 END FROM tm"
                + " ORDER BY a",
                ones},
            {"SELECT id, CASE k NOT IN (SELECT k FROM w3 WHERE p.id > 0) WHEN TRUE THEN 1 ELSE 1 END FROM p ORDER BY id",
                "1|1 ;; 2|1 ;; 3|1 ;; 4|1 ;; 5|1"},
        });
    }
}
