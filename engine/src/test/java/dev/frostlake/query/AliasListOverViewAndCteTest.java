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
 * A view and a common table expression read under an alias column list hand out their values by the list's names: a
 * column the statement names only by the list's name is read and not left uncomputed.
 */
public class AliasListOverViewAndCteTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (a INT, b INT)");
        engine.execute("INSERT INTO t VALUES (1, 2)");
        engine.execute("CREATE VIEW v AS SELECT a, b FROM t");
        engine.execute("CREATE VIEW w AS SELECT 1 a, 2 b");
    }

    @Test
    public void aRenamedColumnHoldsItsValue() {
        assertCells(new String[][] {
            {"SELECT s.y FROM v s (x, y)",
                "2", ENGINE_ONLY},
            {"SELECT y, x FROM w s (x, y)",
                "2|1", ENGINE_ONLY},
            {"SELECT s.y FROM w s (x, y) WHERE s.y = 2",
                "2", ENGINE_ONLY},
            {"WITH c AS (SELECT 1 a, 2 b) SELECT s.y FROM c s (x, y)",
                "2", ENGINE_ONLY},
            {"WITH c AS (SELECT a, b FROM t) SELECT y + 1 FROM c s (x, y)",
                "3", ENGINE_ONLY},
            {"WITH c (a, b) AS (SELECT 1, 2) SELECT s.y FROM c s (x, y) JOIN t ON t.b = s.y",
                "2", ENGINE_ONLY},
            {"SELECT s.b FROM v s (x, y)",
                "2", ENGINE_ONLY},
            {"UPDATE t SET b = s.y + 1 FROM v s (x, y) WHERE t.a = s.x",
                "1|0", ENGINE_ONLY},
            {"SELECT * FROM t",
                "1|3", ENGINE_ONLY},
        });
    }
}
