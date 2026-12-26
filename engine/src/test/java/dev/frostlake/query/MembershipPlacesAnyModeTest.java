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

/** The places a null-testing membership is refused in by default answer it where every correlated shape is answered. */
@AnyCorrelatedSubqueries
public class MembershipPlacesAnyModeTest extends MeasuredCellsTestSupport {

    @Test
    public void joinConditionsAndSetValuesAreComputed() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE t AS SELECT id, k, NULL::VARCHAR AS s FROM o");
        assertCells(new String[][] {
            {"SELECT o.id FROM o JOIN nn ON nn.k = 1 AND EXISTS (SELECT 1 FROM nn AS i WHERE o.k IS NULL)", "3", ENGINE_ONLY},
            {"UPDATE t SET s = CASE WHEN EXISTS (SELECT 1 FROM nn WHERE t.k IS NULL) THEN 'y' END", "3|0", ENGINE_ONLY},
            {"SELECT id, s FROM t ORDER BY id", "1|null ;; 2|null ;; 3|y", ENGINE_ONLY},
        });
    }
}
