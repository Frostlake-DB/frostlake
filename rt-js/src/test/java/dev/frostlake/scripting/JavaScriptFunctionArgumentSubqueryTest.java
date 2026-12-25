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

package dev.frostlake.scripting;

import dev.frostlake.AnyCorrelatedSubqueries;
import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A correlated subquery written as the argument of a JavaScript function is computed for each outer row and handed
 * to the function as a value, as it is under a built-in call.
 */
@AnyCorrelatedSubqueries
public class JavaScriptFunctionArgumentSubqueryTest extends MeasuredCellsTestSupport {

    @Test
    public void theSubqueryIsComputedForEachRow() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE FUNCTION fj(x FLOAT) RETURNS FLOAT LANGUAGE JAVASCRIPT AS 'return X + 1'");
        assertEngineAnswer("66.0 ;; 68.0",
            "SELECT fj((SELECT MAX(fz.id + g.v) FROM g)) FROM fz ORDER BY 1");
        assertEngineAnswer("66.0 ;; 68.0",
            "SELECT ABS(fj((SELECT MAX(fz.id + g.v) FROM g))) FROM fz ORDER BY 1");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz WHERE fj((SELECT MAX(fz.id + g.v) FROM g)) > 0 ORDER BY 1");
    }
}
