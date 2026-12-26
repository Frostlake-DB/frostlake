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
 * A bare USING or NATURAL key read by a correlated subquery is the merged key, the first of its copies that is
 * not NULL, in the select list, WHERE, IN, under GROUP BY and past a later join; a LATERAL derived table reads
 * the relations to its left one by one and refuses the bare key as ambiguous, while a LATERAL table function's
 * argument reads the merged key and refuses a name an ON join shares (all live-verified).
 */
public class MergedKeyCorrelationRestrictedTest extends MeasuredCellsTestSupport {

    @Test
    public void lateralItemsReadTheKeyAsTheAccountDoes() {
        assertAnswer("Table P727 successfully created.", "CREATE OR REPLACE TABLE p727 (kk INT, v INT)");
        assertAnswer("2", "INSERT INTO p727 VALUES (1, 10), (2, 20)");
        assertAnswer("Table Q727 successfully created.", "CREATE OR REPLACE TABLE q727 (kk INT, w INT)");
        assertAnswer("2", "INSERT INTO q727 VALUES (1, 30), (3, 40)");
        assertAnswer("Table R727 successfully created.", "CREATE OR REPLACE TABLE r727 (k INT, z INT)");
        assertAnswer("3", "INSERT INTO r727 VALUES (1, 100), (2, 200), (3, 300)");
        assertAnswer("1|1 ;; 2|2 ;; 3|3",
            "SELECT kk, f.value FROM p727 FULL JOIN q727 USING (kk), LATERAL FLATTEN(input => ARRAY_CONSTRUCT(kk)) f "
                + "ORDER BY 1");
        assertAnswer("1|100 ;; 2|200",
            "SELECT kk, x.z FROM p727 FULL JOIN q727 USING (kk), LATERAL (SELECT z FROM r727 WHERE r727.k = p727.kk) "
                + "x ORDER BY 1");
        assertAnswer("1|100 ;; 3|300",
            "SELECT kk, x.z FROM p727 FULL JOIN q727 USING (kk), LATERAL (SELECT z FROM r727 WHERE r727.k = q727.kk) "
                + "x ORDER BY 1");
        assertAnswer("1|1 ;; 2|2 ;; 3|3",
            "SELECT kk, s.value FROM p727 FULL JOIN q727 USING (kk), TABLE(SPLIT_TO_TABLE(kk::VARCHAR, ',')) s ORDER "
                + "BY 1");
        assertAnswer("REFUSED SQL compilation error: | ambiguous column name 'KK'",
            "SELECT kk, x.z FROM p727 NATURAL JOIN q727, LATERAL (SELECT z FROM r727 WHERE r727.k = kk) x ORDER BY 1");
        assertAnswer("REFUSED SQL compilation error: | ambiguous column name 'KK'",
            "SELECT kk, x.z FROM p727 JOIN q727 USING (kk), LATERAL (SELECT z FROM r727 WHERE r727.k = kk) x ORDER "
                + "BY 1");
        assertAnswer("REFUSED SQL compilation error: | ambiguous column name 'KK'",
            "SELECT kk, x.e FROM p727 FULL JOIN q727 USING (kk), LATERAL (SELECT kk + 0 AS e) x ORDER BY 1");
        assertAnswer("1 ;; 2 ;; 3",
            "SELECT kk FROM p727 FULL JOIN q727 USING (kk) WHERE kk IN (SELECT k FROM r727 WHERE r727.k <= kk) ORDER "
                + "BY 1");
        assertAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 12",
            "SELECT kk, (SELECT COUNT(*) FROM r727 WHERE r727.k IN (SELECT r2.k FROM r727 r2 WHERE r2.k <= kk)) n "
                + "FROM p727 FULL JOIN q727 USING (kk) ORDER BY 1");
        assertAnswer("1|1 ;; 2|2 ;; 3|3",
            "SELECT kk, (SELECT COUNT(*) FROM r727 WHERE r727.k <= kk) m FROM p727 FULL JOIN q727 USING (kk) JOIN "
                + "r727 rr ON rr.k = kk ORDER BY 1");
        assertAnswer("1|100 ;; 2|200 ;; 3|300",
            "SELECT kk, x.z FROM p727 FULL JOIN q727 USING (kk) JOIN r727 rr ON rr.k = kk, LATERAL (SELECT rr.z AS "
                + "z) x ORDER BY 1");
        assertAnswer("REFUSED SQL compilation error: | ambiguous column name 'KK'",
            "SELECT kk, x.z FROM p727 FULL JOIN q727 USING (kk) JOIN r727 rr ON rr.k = kk, LATERAL (SELECT z FROM "
                + "r727 WHERE r727.k = kk) x ORDER BY 1");
        assertAnswer("1|1 ;; 2|2 ;; 3|3",
            "SELECT kk, (SELECT COUNT(*) FROM r727 WHERE r727.k <= kk) m FROM p727 FULL JOIN q727 USING (kk) GROUP "
                + "BY kk ORDER BY 1");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 96 | found QUALIFY clause but no window "
                + "function.",
            "SELECT kk, (SELECT COUNT(*) FROM r727 WHERE r727.k <= kk) m FROM p727 FULL JOIN q727 USING (kk) QUALIFY "
                + "m >= 1 ORDER BY 1");
        assertAnswer("REFUSED SQL compilation error: | ambiguous column name 'KK'",
            "SELECT kk, x.z FROM p727 FULL JOIN q727 USING (kk), LATERAL (SELECT MAX(z) z FROM r727 WHERE r727.k <= "
                + "kk) x ORDER BY 1");
    }
}
