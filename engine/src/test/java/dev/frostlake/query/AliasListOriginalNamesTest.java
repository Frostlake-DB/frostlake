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
 * Under its relation's alias a column answers to the name it has in its source behind the name an alias column list
 * gives it, and the source's name is asked first. Without the alias only the list's names resolve.
 */
public class AliasListOriginalNamesTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (k INT, a INT)");
        engine.execute("INSERT INTO t VALUES (1, NULL), (NULL, 7)");
    }

    @Test
    public void theSourcesNamesAreReadUnderTheAlias() {
        assertCells(new String[][] {
            {"SELECT s.column1 FROM VALUES (1) s (x) WHERE s.column1 = 1",
                "1"},
            {"SELECT s.a FROM (SELECT 1 a) s (x)",
                "1"},
            {"SELECT s.k FROM t s (x, y) ORDER BY 1",
                "1 ;; null"},
            {"SELECT s.column2 FROM VALUES (1, 2) s (column2, z)",
                "2"},
        });
    }

    @Test
    public void aBareNameIsTheListsAlone() {
        assertCells(new String[][] {
            {"SELECT column1 FROM VALUES (1) s (x)",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier "
                + "'COLUMN1'", ENGINE_ONLY},
            {"SELECT column2 FROM VALUES (1, 2) s (column2, z)",
                "1", ENGINE_ONLY},
            {"SELECT s.nosuch FROM VALUES (1) s (x)",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier "
                + "'S.NOSUCH'", ENGINE_ONLY},
        });
    }

    @Test
    public void everyClauseAndEveryKindOfSourceReadsThem() {
        assertCells(new String[][] {
            {"SELECT s.a FROM (SELECT * FROM t) s (x, y) WHERE s.k IS NULL",
                "7", ENGINE_ONLY},
            {"SELECT s.k, COUNT(*) FROM t s (x, y) GROUP BY s.k HAVING s.k = 1",
                "1|1", ENGINE_ONLY},
            {"SELECT s.y FROM t s (x, y) ORDER BY s.a",
                "7 ;; null", ENGINE_ONLY},
            {"SELECT s.value FROM TABLE(FLATTEN([1, 2])) s (a, b, c, d, e, f) ORDER BY 1",
                "1 ;; 2", ENGINE_ONLY},
            {"SELECT s.value FROM TABLE(SPLIT_TO_TABLE('a,b', ',')) s (a, b, c) ORDER BY 1",
                "a ;; b", ENGINE_ONLY},
            {"SELECT q.column1, s.k FROM (VALUES (1) q (x)) JOIN t s (u, v) ON s.k = q.column1",
                "1|1", ENGINE_ONLY},
            {"WITH c AS (SELECT 1 a, 2 b), d AS (SELECT s.b FROM c s (x, y)) SELECT d.b FROM d",
                "2", ENGINE_ONLY},
            {"SELECT s.k FROM t s (x, y) UNION ALL SELECT s.a FROM t s (x, y) ORDER BY 1",
                "1 ;; 7 ;; null ;; null", ENGINE_ONLY},
            {"SELECT EXISTS (SELECT 1 FROM t i WHERE i.k = s.k) q FROM t s (x, y) ORDER BY 1",
                "false ;; true", ENGINE_ONLY},
            {"SELECT EXISTS (SELECT 1 FROM t s WHERE s.k = 1) q FROM t s (x, y)",
                "true ;; true", ENGINE_ONLY},
            {"SELECT s.* FROM t s (x, y) WHERE s.k = 1",
                "1|null", ENGINE_ONLY},
        });
    }

    @Test
    public void aViewAndATableOverSuchAQueryNameTheColumnAsItIsRead() {
        assertCells(new String[][] {
            {"CREATE VIEW vw AS SELECT s.k FROM t s (x, y)",
                "View VW successfully created.", ENGINE_ONLY},
            {"SELECT k FROM vw WHERE k = 1",
                "1", ENGINE_ONLY},
            {"CREATE TABLE ct AS SELECT s.k FROM t s (x, y)",
                "Table CT successfully created.", ENGINE_ONLY},
            {"SELECT k FROM ct WHERE k = 1",
                "1", ENGINE_ONLY},
        });
    }

    @Test
    public void aStatementThatChangesRowsReadsThem() {
        assertCells(new String[][] {
            {"MERGE INTO t USING VALUES (1, 5) s (x, y) ON t.k = s.column1 WHEN MATCHED THEN UPDATE SET a = "
                + "s.column2",
                "1"},
            {"SELECT * FROM t ORDER BY k",
                "1|5 ;; null|7"},
            {"MERGE INTO t USING (SELECT 9 q, 8 w) s (x, y) ON t.k = s.q WHEN NOT MATCHED THEN INSERT (k, a) "
                + "VALUES (s.q, s.w)",
                "1", ENGINE_ONLY},
            {"UPDATE t SET a = s.column2 FROM VALUES (1, 50) s (x, y) WHERE t.k = s.column1",
                "1|0", ENGINE_ONLY},
            {"SELECT * FROM t ORDER BY k",
                "1|50 ;; 9|8 ;; null|7", ENGINE_ONLY},
            {"DELETE FROM t USING VALUES (9) s (x) WHERE t.k = s.column1",
                "1", ENGINE_ONLY},
            {"MERGE INTO t USING VALUES (1) s (x) ON t.k = s.column1 WHEN MATCHED THEN DELETE",
                "1"},
            {"SELECT * FROM t",
                "null|7"},
        });
    }

    @Test
    public void aRefusalBehindAReferenceNamesThePlaceItWasWrittenAt() {
        engine.execute("CREATE TABLE plc (sid INT)");
        assertCells(new String[][] {
            {"SELECT s.sid, nosuch FROM plc s (longername)",
                "REFUSED SQL compilation error: error line 1 at position 14 | invalid identifier 'NOSUCH'", ENGINE_ONLY},
            {"SELECT s.sid AS z, 1 AS y FROM plc s (x) WHERE s.sid = 1 ORDER BY nosuch",
                "REFUSED SQL compilation error: error line 1 at position 66 | invalid identifier 'NOSUCH'", ENGINE_ONLY},
            {"MERGE INTO plc USING (SELECT 1 a) s (longername) ON plc.sid = s.a WHEN MATCHED THEN UPDATE SET sid = nosuch",
                "REFUSED SQL compilation error: error line 1 at position 101 | invalid identifier 'NOSUCH'", ENGINE_ONLY},
        });
    }
}
