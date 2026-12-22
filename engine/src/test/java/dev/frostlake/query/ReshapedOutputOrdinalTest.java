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
 * An ORDER BY position counts the columns a PIVOT or UNPIVOT answers, not those of the relation it reads (the
 * UNPIVOT cells over a table and a view live-verified).
 */
public class ReshapedOutputOrdinalTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE g (dept VARCHAR, sal INT)");
        engine.execute("INSERT INTO g VALUES ('a', 1), ('b', 5)");
        engine.execute("CREATE OR REPLACE VIEW gv AS SELECT * FROM g");
    }

    @Test
    public void anUnpivotAnswersMoreColumnsThanItReads() {
        assertAnswer("a|SAL|1 ;; b|SAL|5", "SELECT * FROM g UNPIVOT (v FOR k IN (sal)) ORDER BY 1, 3");
        assertAnswer("a|SAL|1 ;; b|SAL|5", "SELECT * FROM gv UNPIVOT (v FOR k IN (sal)) ORDER BY 1, 3");
        assertAnswer("a|SAL|1 ;; b|SAL|5",
            "WITH c AS (SELECT * FROM g) SELECT * FROM c UNPIVOT (v FOR k IN (sal)) ORDER BY 1, 3");
        assertEngineAnswer("b|SAL|5 ;; a|SAL|1", "SELECT * FROM g UNPIVOT (v FOR k IN (sal)) ORDER BY 3 DESC");
        assertAnswer("REFUSED SQL compilation error: | [4] is not a valid order by expression",
            "SELECT * FROM g UNPIVOT (v FOR k IN (sal)) ORDER BY 4");
    }

    @Test
    public void aPivotAnswersTheColumnsItsListNames() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, dept VARCHAR, sal INT)");
        engine.execute("INSERT INTO p VALUES (1, 'a', 1), (2, 'b', 5)");
        assertEngineAnswer("2|null|5 ;; 1|1|null", "SELECT * FROM p PIVOT (SUM(sal) FOR dept IN ('a', 'b')) ORDER BY 3, 1");
        assertEngineAnswer("2|null|5 ;; 1|1|null",
            "SELECT * FROM p PIVOT (SUM(sal) FOR dept IN (ANY ORDER BY dept)) ORDER BY 3, 1");
        assertAnswer("REFUSED SQL compilation error: | [4] is not a valid order by expression",
            "SELECT * FROM p PIVOT (SUM(sal) FOR dept IN ('a', 'b')) ORDER BY 4");
    }
}
