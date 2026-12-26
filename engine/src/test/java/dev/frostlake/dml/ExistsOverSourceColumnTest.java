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
package dev.frostlake.dml;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * An EXISTS an UPDATE or a MERGE assigns is FALSE for a source's column holding NULL, where one over the target's own
 * column holding NULL is NULL.
 */
public class ExistsOverSourceColumnTest extends MeasuredCellsTestSupport {

    @Test
    public void aSourceColumnHoldingNullIsFalse() {
        engine.execute("CREATE OR REPLACE TABLE t (k INT, a INT, b BOOLEAN)");
        engine.execute("INSERT INTO t VALUES (1, 2, TRUE), (NULL, 3, FALSE), (2, 5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT)");
        engine.execute("INSERT INTO i VALUES (1)");
        engine.execute("UPDATE t SET b = EXISTS (SELECT 1 FROM i WHERE i.k = s.q) FROM (SELECT NULL::INT AS q) s");
        assertCells(new String[][] {
            {"SELECT k, b FROM t ORDER BY a", "1|false ;; null|false ;; 2|false"},
        });
    }

    @Test
    public void aMergeSourceColumnHoldingNullIsFalse() {
        engine.execute("CREATE OR REPLACE TABLE t (k INT, a INT, b BOOLEAN)");
        engine.execute("INSERT INTO t VALUES (1, 2, TRUE), (NULL, 3, FALSE), (2, 5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT)");
        engine.execute("INSERT INTO i VALUES (1)");
        engine.execute("MERGE INTO t USING (SELECT NULL::INT AS q) src ON TRUE WHEN MATCHED THEN UPDATE SET b "
                     + "= EXISTS (SELECT 1 FROM i WHERE i.k = src.q)");
        assertCells(new String[][] {
            {"SELECT k, b FROM t ORDER BY a", "1|false ;; null|false ;; 2|false"},
        });
    }

    @Test
    public void aTargetColumnHoldingNullStaysNull() {
        engine.execute("CREATE OR REPLACE TABLE t (k INT, a INT, b BOOLEAN)");
        engine.execute("INSERT INTO t VALUES (1, 2, TRUE), (NULL, 3, FALSE), (2, 5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT)");
        engine.execute("INSERT INTO i VALUES (1)");
        engine.execute("UPDATE t SET b = EXISTS (SELECT 1 FROM i WHERE i.k = t.k)");
        assertCells(new String[][] {
            {"SELECT k, b FROM t ORDER BY a", "1|true ;; null|null ;; 2|false"},
        });
    }
}
