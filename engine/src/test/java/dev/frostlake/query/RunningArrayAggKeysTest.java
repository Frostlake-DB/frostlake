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

/** ARRAY_AGG over the running frame an ORDER BY implies takes one ORDER BY key. */
public class RunningArrayAggKeysTest extends MeasuredCellsTestSupport {

    @Test
    public void aSecondKeyIsRefused() {
        engine.execute("CREATE TABLE t (g INT, a INT, b INT)");
        engine.execute("INSERT INTO t VALUES (1, 1, 1), (1, 2, 2)");
        assertCells(new String[][] {
            {"SELECT ARRAY_AGG(a) OVER (ORDER BY a, b) AS l FROM VALUES (1, 1), (2, 2) t(a, b)",
                "REFUSED SQL compilation error: error line 0 at position -1 | Window frame 'RANGE BETWEEN "
                    + "UNBOUNDED PRECEDING AND CURRENT ROW' allows only one ORDER BY expression."},
            {"SELECT ARRAY_AGG(a) OVER (PARTITION BY g ORDER BY a, b) FROM t",
                "REFUSED SQL compilation error: error line 0 at position -1 | Window frame 'RANGE BETWEEN "
                    + "UNBOUNDED PRECEDING AND CURRENT ROW' allows only one ORDER BY expression."},
            {"SELECT ARRAY_AGG(a) OVER (PARTITION BY g ORDER BY a, b) FROM t WHERE FALSE",
                "REFUSED SQL compilation error: error line 0 at position -1 | Window frame 'RANGE BETWEEN "
                    + "UNBOUNDED PRECEDING AND CURRENT ROW' allows only one ORDER BY expression."},
            {"SELECT ARRAY_AGG(a) OVER (ORDER BY a, b RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) "
                    + "FROM t",
                "REFUSED SQL compilation error: error line 0 at position -1 | Window frame 'RANGE BETWEEN "
                    + "UNBOUNDED PRECEDING AND CURRENT ROW' allows only one ORDER BY expression.",
                ENGINE_ONLY},
            {"SELECT LISTAGG(a, ',') OVER (ORDER BY a, b) AS l FROM VALUES (1, 1), (2, 2) t(a, b)",
                "REFUSED SQL compilation error: error line 1 at position 23 | Cumulative window frame unsupported "
                    + "for function LISTAGG"},
            {"SELECT a, ARRAY_SIZE(ARRAY_AGG(a) OVER (ORDER BY a)) FROM t ORDER BY 1",
                "1|1 ;; 2|2"},
            {"SELECT a, ARRAY_SIZE(ARRAY_AGG(a) OVER (ORDER BY a, b ROWS BETWEEN UNBOUNDED PRECEDING AND "
                    + "CURRENT ROW)) FROM t ORDER BY 1",
                "1|1 ;; 2|2"},
            {"SELECT a, SUM(a) OVER (ORDER BY a, b) FROM t ORDER BY 1",
                "1|1 ;; 2|3"}
        });
    }
}
