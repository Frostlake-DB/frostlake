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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A MERGE reads a bare VALUES list as its source, as it reads one in parentheses; a comma after the list's last row
 * starts another row, so what no row can open is refused there (live-verified).
 */
public class MergeBareValuesSourceTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void createTable() {
        engine.execute("CREATE TABLE t (k INT, a INT)");
        engine.execute("INSERT INTO t VALUES (1, 2), (NULL, 3)");
    }

    @Test
    public void aBareValuesListIsTheSource() {
        engine.execute("MERGE INTO t USING VALUES (1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7");
        assertAnswer("1|7 ;; null|3", "SELECT k, a FROM t ORDER BY k");
        engine.execute("MERGE INTO t USING VALUES (1), (2) AS s (x) ON t.k = s.x WHEN MATCHED THEN UPDATE SET a = 9");
        assertAnswer("1|9 ;; null|3", "SELECT k, a FROM t ORDER BY k");
        engine.execute("MERGE INTO t USING VALUES (1, 5) AS s (x, y) ON t.k = s.x WHEN MATCHED THEN UPDATE SET a = s.y");
        assertAnswer("1|5 ;; null|3", "SELECT k, a FROM t ORDER BY k");
        engine.execute("""
            MERGE INTO t USING VALUES (2, 6) s (x, y) ON t.k = s.x
            WHEN NOT MATCHED THEN INSERT (k, a) VALUES (s.x, s.y)""");
        assertAnswer("1|5 ;; 2|6 ;; null|3", "SELECT k, a FROM t ORDER BY k");
    }

    @Test
    public void aCommaAfterTheListStartsAnotherRow() {
        assertCells(new String[][] {
            {"MERGE INTO t USING VALUES (1), t u ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected 't'. | syntax error "
                    + "line 1 at position 33 unexpected 'u'."},
            {"MERGE INTO t USING VALUES (1), ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 31 unexpected 'ON'."},
            {"MERGE INTO t USING VALUES (1), (SELECT 2) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 32 unexpected 'SELECT'."},
            {"MERGE INTO t USING VALUES ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected 'ON'."},
        });
    }
}
