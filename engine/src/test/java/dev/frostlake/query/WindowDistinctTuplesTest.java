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

/** COUNT(DISTINCT …) with an OVER clause counts each combination of its arguments once, as the grouped call does. */
public class WindowDistinctTuplesTest extends MeasuredCellsTestSupport {

    @Test
    public void combinationsCountOnce() {
        assertCells(new String[][] {
            {"SELECT COUNT(DISTINCT a, b) OVER () AS n FROM VALUES (1, 1), (1, 1), (2, 2) t(a, b)",
                "2 ;; 2 ;; 2"},
            {"SELECT COUNT(DISTINCT a, b) OVER (PARTITION BY a) AS n FROM VALUES (1, 1), (1, 1), (2, 2), (2, "
                    + "NULL) t(a, b)",
                "1 ;; 1 ;; 1 ;; 1"},
            {"SELECT COUNT(DISTINCT t.*) OVER () AS n FROM VALUES (1, 1), (1, 1), (2, 2), (2, NULL) t(a, b)",
                "2 ;; 2 ;; 2 ;; 2"},
            {"SELECT COUNT(DISTINCT t.*) AS n FROM VALUES (1, 1), (1, 1), (2, 2), (2, NULL) t(a, b)",
                "2"},
            {"SELECT COUNT(DISTINCT a, t.*) OVER () AS n FROM VALUES (1, 1), (1, 1), (2, 2) t(a, b)",
                "2 ;; 2 ;; 2"},
            {"SELECT COUNT(a, b) OVER () AS n FROM VALUES (1, 1), (1, 1), (2, NULL) t(a, b)",
                "2 ;; 2 ;; 2"},
            {"SELECT COUNT(DISTINCT v, 1) OVER () AS n FROM (SELECT 1::VARIANT AS v UNION ALL SELECT "
                    + "1.0::VARIANT)",
                "1 ;; 1"}
        });
    }

    @Test
    public void aDistinctObjectDropsARepeatedPairOnly() {
        assertCells(new String[][] {
            {"SELECT OBJECT_AGG(DISTINCT k, v::VARIANT) OVER () AS o FROM VALUES ('a', 1), ('a', 1) t(k, v)",
                "{\"a\":1} ;; {\"a\":1}"},
            {"SELECT OBJECT_AGG(DISTINCT k, v::VARIANT) OVER () AS o FROM VALUES ('a', 1), ('a', 2) t(k, v)",
                "REFUSED Duplicate field key 'a'",
                ENGINE_ONLY}
        });
    }
}
