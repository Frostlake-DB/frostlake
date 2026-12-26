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
 * A MERGE's VALUES source, in parentheses or bare, is a relation of its own: its columns are COLUMN1 to COLUMNn,
 * read qualified by the source's alias or unqualified, unless an alias list renames them. A fault after the source's
 * alias, before the ON, is refused there and the statement read on from its ON (all live-verified).
 */
public class MergeValuesSourceColumnsTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void createTable() {
        engine.execute("CREATE TABLE t (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 2, TRUE, 'x'), (NULL, 3, FALSE, 'y')");
    }

    @Test
    public void theSourceColumnsAreColumnOneToN() {
        assertAnswer("1", "MERGE INTO t USING (VALUES (1)) s ON t.k = s.column1 WHEN MATCHED THEN UPDATE SET a = 8");
        assertAnswer("1|8 ;; null|3", "SELECT k, a FROM t ORDER BY k");
        assertAnswer("1", "MERGE INTO t USING VALUES (1) ON k = column1 WHEN MATCHED THEN DELETE");
        assertAnswer("null|3", "SELECT k, a FROM t ORDER BY k");
    }

    @Test
    public void anAliasListRenamesThem() {
        assertAnswer("1", "MERGE INTO t USING VALUES (1, 5) AS s (x, y) ON t.k = s.x WHEN MATCHED THEN UPDATE SET a = s.y");
        assertAnswer("1|5 ;; null|3", "SELECT k, a FROM t ORDER BY k");
        assertAnswer("1", """
            MERGE INTO t USING VALUES (2, 6) s (x, y) ON t.k = s.x
            WHEN NOT MATCHED THEN INSERT (k, a) VALUES (s.x, s.y)""");
        assertAnswer("1|5 ;; 2|6 ;; null|3", "SELECT k, a FROM t ORDER BY k");
    }

    @Test
    public void theColumnsAreReadEverywhereAndNothingElseIs() {
        assertAnswer("1", "MERGE INTO t USING VALUES (3, 'q') s ON t.k = s.column1 "
            + "WHEN NOT MATCHED THEN INSERT (k, s) VALUES (s.column1, s.column2)");
        assertAnswer("1", "MERGE INTO t USING VALUES (1) s ON t.k = column1 WHEN MATCHED THEN UPDATE SET a = column1 + 10");
        assertAnswer("1", "MERGE INTO t USING VALUES (1) ON t.k = \"VALUES\".column1 WHEN MATCHED THEN UPDATE SET a = 4");
        assertAnswer("1|4|x ;; 3|null|q ;; null|3|y", "SELECT k, a, s FROM t ORDER BY k");
        assertCells(new String[][] {
            {"MERGE INTO t USING VALUES (1) s ON t.k = s.k WHEN MATCHED THEN DELETE",
                "REFUSED SQL compilation error: error line 1 at position 41 | invalid identifier 'S.K'"},
            {"MERGE INTO t USING VALUES (1) s ON t.k = s.column2 WHEN MATCHED THEN DELETE",
                "REFUSED SQL compilation error: error line 1 at position 41 | invalid identifier 'S.COLUMN2'"},
            {"MERGE INTO t USING VALUES (1),(2) s ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED Duplicate row detected during DML action | Row Values: [1, 4, 1, \"x\"]"},
        });
    }

    @Test
    public void aFaultAfterTheSourceAliasReadsOnFromTheOn() {
        engine.execute("CREATE TABLE src (x INT)");
        assertCells(new String[][] {
            {"MERGE INTO t USING src s AT(OFFSET => -1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 25 unexpected 'AT'."},
            {"MERGE INTO t USING (VALUES (1)) s AT(OFFSET => -1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'AT'."},
            {"MERGE INTO t USING (VALUES (1)) s AT(OFFSET => -1) ON t.k = 1 WHEN NOT MATCHED THEN INSERT (k) "
                + "VALUES (1)",
                "REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected 'AT'."},
            {"MERGE INTO t USING VALUES (1) AT(OFFSET => -1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected '=>'."},
            {"MERGE INTO t USING src s (x) zz ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected 'zz'. | syntax error "
                    + "line 1 at position 76 unexpected '='."},
            {"MERGE INTO t USING src AT(OFFSET => -1) s AT(OFFSET => -1) ON t.k = 1 WHEN MATCHED THEN UPDATE SET "
                + "a = = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'AT'. | syntax error "
                    + "line 1 at position 103 unexpected '='."},
            {"MERGE INTO t USING src AS s, t ON t.k = 1 WHEN MATCHED THEN UPDATE SET a = = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected ','."},
            {"MERGE INTO t USING src s (x) zz WHEN MATCHED THEN UPDATE SET a = 7",
                "REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected 'zz'."},
        });
    }
}
