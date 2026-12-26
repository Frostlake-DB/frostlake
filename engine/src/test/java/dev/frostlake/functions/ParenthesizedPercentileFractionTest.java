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

package dev.frostlake.functions;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/** A percentile's fraction may stand in parentheses, which say nothing in the plan. */
public class ParenthesizedPercentileFractionTest extends MeasuredCellsTestSupport {

    @Test
    public void theFractionReadsWithoutThem() {
        engine.execute("CREATE TABLE t (x INT, g INT)");
        engine.execute("INSERT INTO t VALUES (1, 1), (2, 1), (5, 2)");
        assertCells(new String[][] {
            {"SELECT PERCENTILE_CONT((0.5)) WITHIN GROUP (ORDER BY x) AS p, APPROX_PERCENTILE(x, (0.5)) = 2 AS q FROM "
                    + "VALUES (1), (2), (3) t(x)",
                "2.000|true"},
            {"SELECT APPROX_PERCENTILE(x, (0.5)), APPROX_PERCENTILE(x, ((0.5))), APPROX_PERCENTILE(x, "
                    + "(+0.5)) FROM t",
                "2.0|2.0|2.0",
                ENGINE_ONLY},
            {"SELECT APPROX_PERCENTILE(x, (0.5)) OVER (PARTITION BY g) AS p FROM t ORDER BY 1",
                "1.5 ;; 1.5 ;; 5.0",
                ENGINE_ONLY},
            {"SELECT PERCENTILE_CONT((0.5)) WITHIN GROUP (ORDER BY x), PERCENTILE_DISC(((0.5))) WITHIN GROUP "
                    + "(ORDER BY x) FROM t",
                "2.000|2",
                ENGINE_ONLY},
            {"SELECT PERCENTILE_CONT((0.5)) WITHIN GROUP (ORDER BY x) OVER (PARTITION BY g) AS p FROM t "
                    + "ORDER BY 1",
                "1.500 ;; 1.500 ;; 5.000",
                ENGINE_ONLY},
            {"SELECT PERCENTILE_CONT((1.5)) WITHIN GROUP (ORDER BY x) FROM t",
                "REFUSED Invalid parameter value: 1.5. Reason: percentile must be between 0 and 1",
                ENGINE_ONLY},
            {"SELECT APPROX_PERCENTILE(x, 0.5), PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY x) FROM VALUES "
                    + "('inf'::FLOAT), (2::FLOAT) t(x)",
                "Infinity|Infinity",
                ENGINE_ONLY}
        });
    }
}
