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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * An outer name standing where the statistics prove no row reads it correlates nothing: an argument of
 * COALESCE, NVL or IFNULL after one that holds no NULL, the third argument of NVL2 beside a first that holds
 * none, and the branch of IFF or of a searched CASE that a settled condition leaves out. Over a g.id holding
 * no NULL, {@code COALESCE(g.id, fz.id) = 5} filters g alone, where GREATEST, the outer name written first
 * and a column holding a NULL keep the correlation and its refusal. Every cell is live-verified.
 */
public class CorrelatedUnreachedOperandRestrictedTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE gn (id INT, v INT)");
        engine.execute("INSERT INTO gn VALUES (5, 50), (NULL, 60)");
    }

    @Test
    public void anOperandARowMayReachKeepsTheRefusal() {
        assertCells(new String[][] {
            {"SELECT id, (SELECT SUM(v) FROM g WHERE GREATEST(g.id, fz.id) = 5) FROM fz ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT SUM(v) FROM g WHERE COALESCE(fz.id, g.id) = 5) FROM fz ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT SUM(v) FROM gn WHERE COALESCE(gn.id, fz.id) = 5) FROM fz ORDER BY id",
                unsupportedAt(12)},
        });
    }
}
