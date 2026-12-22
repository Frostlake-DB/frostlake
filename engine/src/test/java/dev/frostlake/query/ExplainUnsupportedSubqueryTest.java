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
 * A correlated subquery the account cannot evaluate is refused under EXPLAIN as the statement itself is refused, at its
 * place in the EXPLAIN (live-verified): under each EXPLAIN form, after a line break, inside a CTE, a derived table, a
 * CREATE TABLE AS and an INSERT, and for a membership as for a scalar subquery. The query is judged by the rows it
 * reads, so it is planned where a run reads no row the subquery is asked for or its outer relation holds one stored row
 * at most. A view whose body holds such a subquery is refused under the view's name, the outer view's where one view
 * reads another, whether the statement reads it or explains reading it. A value's subquery that is the plain join of
 * one equality is answered, so it is planned and explained in every one of these places.
 */
public class ExplainUnsupportedSubqueryTest extends MeasuredCellsTestSupport {

    /** A scalar subquery correlated to a table of two rows, under each EXPLAIN form and nesting. */
    @Test
    public void aQueryTheAccountAnswersIsAnsweredUnderEveryExplain() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE u48 (id INT, v INT)",
                "Table U48 successfully created."},
            {"INSERT INTO u48 VALUES (1, 10), (2, 20)",
                "2"},
            {"CREATE OR REPLACE TABLE w48 (id INT, v INT)",
                "Table W48 successfully created."},
            {"INSERT INTO w48 VALUES (1, 10)",
                "1"},
            {"CREATE OR REPLACE TABLE e48 (id INT, v INT)",
                "Table E48 successfully created."},
            {"CREATE OR REPLACE TABLE t48 (id INT, y INT)",
                "Table T48 successfully created."},
        });
        assertEngineAnswer(
            "1|10 ;; 2|20",
            "SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U48.ID, (SELECT v "
                + "FROM u48 x WHERE x.id = u48.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|ID|1|1|1024",
            "EXPLAIN SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "GlobalStats: |     partitionsTotal=1 |     partitionsAssigned=1 |     bytesAssigned=1024 | "
                + "Operations: | 1:0     ->Result  U48.ID, (SELECT v FROM u48 x WHERE x.id = u48.id)   | 1:1     "
                + "     ->TableScan  TEST_DB.TEST_SCHEMA.U48  ID  {partitionsTotal=1, partitionsAssigned=1, "
                + "bytesAssigned=1024} | ",
            "EXPLAIN USING TEXT SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "{\"GlobalStats\":{\"partitionsTotal\":1,\"partitionsAssigned\":1,\"bytesAssigned\":1024},\"Operation"
                + "s\":[[{\"id\":0,\"operation\":\"Result\",\"expressions\":[\"U48.ID\",\"(SELECT v FROM u48 x WH"
                + "ERE x.id = u48.id)\"]},{\"id\":1,\"operation\":\"TableScan\",\"objects\":[\"TEST_DB.TEST_SCHEM"
                + "A.U48\"],\"expressions\":[\"ID\"],\"partitionsAssigned\":1,\"partitionsTotal\":1,\"bytesAssign"
                + "ed\":1024,\"parentOperators\":[0]}]]}",
            "EXPLAIN USING JSON SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U48.ID, (SELECT v "
                + "FROM u48 x WHERE x.id = u48.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|ID|1|1|1024",
            "EXPLAIN\nSELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertCells(new String[][] {
            {"EXPLAIN WITH c AS (SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48) SELECT * FROM c",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U48.ID, (SELECT v FROM u48 x WHERE x.id = u48.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|ID|1|1|1024", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM (SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48) q",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U48.ID, (SELECT v FROM u48 x WHERE x.id = u48.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|ID|1|1|1024", ENGINE_ONLY},
        });
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|null|null|null|null "
                + ";; 1|1|[0]|CreateTableAsSelect|null|null|TEST_DB.TEST_SCHEMA.T49|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|ID|1|1|1024",
            "EXPLAIN CREATE TABLE t49 AS SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T48|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|null|1|1|1024",
            "EXPLAIN INSERT INTO t48 SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "Table T49 successfully created.",
            "CREATE TABLE t49 AS SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertEngineAnswer(
            "2",
            "INSERT INTO t48 SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48");
        assertCells(new String[][] {
            {"WITH c AS (SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48) SELECT * FROM c",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"CREATE OR REPLACE VIEW v48 AS SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48",
                "View V48 successfully created."},
            {"SELECT * FROM v48",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM v48",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U48.ID, (SELECT v FROM u48 x WHERE x.id = u48.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U48|null|ID|1|1|1024", ENGINE_ONLY},
        });
        assertEngineAnswer(
            "1",
            "EXECUTE IMMEDIATE $$BEGIN LET r RESULTSET := (SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y "
                + "FROM u48); RETURN 1; END$$");
        assertEngineAnswer(
            "1",
            "EXECUTE IMMEDIATE $$BEGIN\n  LET r RESULTSET := (SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = "
                + "u48.id) y FROM u48);\n  RETURN 1;\nEND$$");
        engine.execute("EXPLAIN SELECT w48.id, (SELECT v FROM w48 x WHERE x.id = w48.id) y FROM w48");
        engine.execute("EXPLAIN SELECT e48.id, (SELECT v FROM e48 x WHERE x.id = e48.id) y FROM e48");
        assertCells(new String[][] {
            {"SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48 WHERE FALSE",
                ""},
        });
        engine.execute("EXPLAIN SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48 WHERE FALSE");
        assertEngineAnswer(
            "",
            "SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48 LIMIT 0");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|0|0|0 ;; 1|0|null|Result|null|null|null|null|null|null ;; "
                + "1|1|[0]|Limit|null|null|rowCount: 0|null|null|null ;; "
                + "1|2|[1]|Generator|null|null|0|null|null|null",
            "EXPLAIN SELECT u48.id, (SELECT v FROM u48 x WHERE x.id = u48.id) y FROM u48 LIMIT 0");
    }

    /** The subquery over a derived relation: refused where a row reaches it, planned where none does. */
    @Test
    public void aDerivedOuterIsJudgedByTheRowsItReads() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE u49 (id INT, v INT)",
                "Table U49 successfully created."},
            {"INSERT INTO u49 VALUES (1, 10), (2, 20)",
                "2"},
            {"SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM u49) d WHERE "
                + "MOD(d.id, 5) = 3",
                ""},
        });
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "u49) d WHERE MOD(d.id, 5) = 3");
        assertEngineAnswer(
            "2|20",
            "SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM u49) d WHERE d.id "
                + "> 1");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U49.ID + 0, (SELECT "
                + "v FROM u49 WHERE u49.id = d.id)|null|null|null ;; 1|1|[0]|Filter|null|null|(U49.ID + 0) > "
                + "1|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U49|null|ID|1|1|1024",
            "EXPLAIN SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM u49) d "
                + "WHERE d.id > 1");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM u49) d WHERE d.id "
                + "> 5",
                ""},
        });
        assertEngineAnswer(
            "1|10",
            "SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM u49) d WHERE d.id "
                + "= 1");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U49.ID + 0, (SELECT "
                + "v FROM u49 WHERE u49.id = d.id)|null|null|null ;; 1|1|[0]|Filter|null|null|(U49.ID + 0) = "
                + "1|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U49|null|ID|1|1|1024",
            "EXPLAIN SELECT d.id, (SELECT v FROM u49 WHERE u49.id = d.id) x FROM (SELECT id + 0 AS id FROM u49) d "
                + "WHERE d.id = 1");
        assertCells(new String[][] {
            {"CREATE OR REPLACE SEQUENCE s49",
                "Sequence S49 successfully created."},
        });
    }

    /** An IN, an EXISTS and an ANY whose subquery the account cannot evaluate. */
    @Test
    public void aMembershipTheAccountRefusesIsRefusedUnderExplain() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE fz50 (id INT, b BOOLEAN)",
                "Table FZ50 successfully created."},
            {"INSERT INTO fz50 VALUES (5, TRUE), (7, FALSE)",
                "2"},
            {"CREATE OR REPLACE TABLE g50 (id INT, v INT)",
                "Table G50 successfully created."},
            {"INSERT INTO g50 VALUES (5, 50), (6, 60)",
                "2"},
            {"CREATE OR REPLACE TABLE h50 (k INT, w INT)",
                "Table H50 successfully created."},
            {"INSERT INTO h50 VALUES (5, 500), (7, 700)",
                "2"},
            {"SELECT id FROM fz50 WHERE id IN (SELECT MAX(v) + fz50.id FROM g50 WHERE FALSE)",
                "", ENGINE_ONLY},
            {"EXPLAIN SELECT id FROM fz50 WHERE id IN (SELECT MAX(v) + fz50.id FROM g50 WHERE FALSE)",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|FZ50.ID|null|null|null ;; 1|1|[0]|Filter|null|null|FZ50.ID IN (SELECT "
                + "MAX(v) + fz50.id FROM g50 WHERE FALSE)|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.FZ5"
                + "0|null|ID|1|1|1024", ENGINE_ONLY},
            {"SELECT id, EXISTS (SELECT 1 FROM g50 LEFT JOIN h50 ON h50.k = g50.id AND h50.k = fz50.id) FROM fz50 "
                + "ORDER BY id",
                "5|true ;; 7|true", ENGINE_ONLY},
            {"EXPLAIN SELECT id, EXISTS (SELECT 1 FROM g50 LEFT JOIN h50 ON h50.k = g50.id AND h50.k = fz50.id) FROM "
                + "fz50 ORDER BY id",
                "null|null|null|GlobalStats|null|null|null|2|2|2048 ;; "
                + "1|0|null|Result|null|null|FZ50.ID, (EXISTS (SELECT 1 FROM g50 LEFT JOIN h50 ON h50.k = g50.id AND "
                + "h50.k = fz50.id))|null|null|null ;; 1|1|[0]|Sort|null|null|FZ50.ID ASC NULLS LAST|null|null|null "
                + ";; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.FZ50, TEST_DB.TEST_SCHEMA.FZ50|null|ID, ID|1|1|1024", ENGINE_ONLY},
            {"SELECT id FROM fz50 WHERE EXISTS (SELECT 1 FROM g50 LEFT JOIN h50 ON h50.k = g50.id AND h50.k = fz50.id)",
                "5 ;; 7", ENGINE_ONLY},
            {"EXPLAIN SELECT id FROM fz50 WHERE EXISTS (SELECT 1 FROM g50 LEFT JOIN h50 ON h50.k = g50.id AND h50.k = "
                + "fz50.id)",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|FZ50.ID|null|null|null ;; 1|1|[0]|Filter|null|null|(EXISTS (SELECT 1 "
                + "FROM g50 LEFT JOIN h50 ON h50.k = g50.id AND h50.k = fz50.id))|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.FZ50|null|ID|1|1|1024", ENGINE_ONLY},
            {"SELECT id FROM fz50 WHERE id = ANY (SELECT MAX(v) + fz50.id FROM g50 WHERE FALSE)",
                "", ENGINE_ONLY},
            {"EXPLAIN SELECT id FROM fz50 WHERE id = ANY (SELECT MAX(v) + fz50.id FROM g50 WHERE FALSE)",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|FZ50.ID|null|null|null ;; 1|1|[0]|Filter|null|null|(FZ50.ID = ANY "
                + "(SELECT MAX(v) + fz50.id FROM g50 WHERE FALSE))|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.FZ50|null|ID|1|1|1024", ENGINE_ONLY},
        });
    }

    /** Views over the refused subquery, read and explained, and INSERTs that write from them. */
    @Test
    public void aViewHoldingSuchASubqueryIsRefusedUnderItsName() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE u51 (id INT, v INT)",
                "Table U51 successfully created."},
            {"INSERT INTO u51 VALUES (1, 10), (2, 20)",
                "2"},
            {"CREATE OR REPLACE TABLE w51 (id INT, v INT)",
                "Table W51 successfully created."},
            {"INSERT INTO w51 VALUES (1, 10)",
                "1"},
            {"CREATE OR REPLACE VIEW v51 AS SELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) y FROM u51",
                "View V51 successfully created."},
            {"SELECT * FROM v51",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM v51",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U51.ID, (SELECT v FROM u51 x WHERE x.id = u51.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|ID|1|1|1024", ENGINE_ONLY},
            {"CREATE OR REPLACE VIEW v52 AS SELECT * FROM v51",
                "View V52 successfully created."},
            {"SELECT * FROM v52",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM v52",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U51.ID, (SELECT v FROM u51 x WHERE x.id = u51.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|ID|1|1|1024", ENGINE_ONLY},
            {"CREATE OR REPLACE VIEW v53 AS SELECT d.id, (SELECT v FROM u51 WHERE u51.id = d.id) x FROM (SELECT id + 0 "
                + "AS id FROM u51) d",
                "View V53 successfully created."},
            {"SELECT * FROM v53",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM v53",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U51.ID + 0, (SELECT v FROM u51 WHERE u51.id = d.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|ID|1|1|1024", ENGINE_ONLY},
            {"CREATE OR REPLACE VIEW v54 AS SELECT id FROM u51 WHERE EXISTS (SELECT 1 FROM w51 LEFT JOIN u51 x ON x.id "
                + "= w51.id AND x.id = u51.id)",
                "View V54 successfully created."},
            {"SELECT * FROM v54",
                "1 ;; 2", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM v54",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U51.ID|null|null|null ;; 1|1|[0]|Filter|null|null|(EXISTS (SELECT 1 "
                + "FROM w51 LEFT JOIN u51 x ON x.id = w51.id AND x.id = u51.id))|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|ID|1|1|1024", ENGINE_ONLY},
            {"CREATE OR REPLACE VIEW v55 AS SELECT w51.id, (SELECT v FROM w51 x WHERE x.id = w51.id) y FROM w51",
                "View V55 successfully created."},
            {"SELECT * FROM v55",
                "1|10"},
        });
        engine.execute("EXPLAIN SELECT * FROM v55");
        assertCells(new String[][] {
            {"SELECT v51.id FROM v51 ORDER BY 1",
                "1 ;; 2"},
            {"EXPLAIN SELECT v51.id FROM v51",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U51.ID|null|null|null "
                + ";; 1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|ID|1|1|1024"},
            {"SELECT * FROM (SELECT * FROM v51) q",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"WITH c AS (SELECT * FROM v51) SELECT * FROM c",
                "1|10 ;; 2|20", ENGINE_ONLY},
            {"SELECT q.id FROM u51 q WHERE q.id IN (SELECT id FROM v51)",
                "1 ;; 2"},
            {"CREATE OR REPLACE FUNCTION f51(k INT) RETURNS INT AS 'SELECT v FROM u51 x WHERE x.id = k'",
                "Function F51 successfully created."},
            {"SELECT id, f51(id) FROM u51 ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated inside Function "
                + "object: F51"},
            {"EXPLAIN SELECT id, f51(id) FROM u51",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated inside Function "
                + "object: F51"},
            {"CREATE OR REPLACE TABLE t51 (id INT, y INT)",
                "Table T51 successfully created."},
        });
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024",
            "EXPLAIN INSERT INTO t51 SELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) y FROM u51");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024",
            "EXPLAIN INSERT INTO t51 (id, y) SELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) y FROM u51");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024",
            "EXPLAIN INSERT OVERWRITE INTO t51 SELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) y FROM u51");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024",
            "EXPLAIN INSERT INTO t51 SELECT d.id, (SELECT v FROM u51 WHERE u51.id = d.id) x FROM (SELECT id + 0 AS id "
                + "FROM u51) d");
        assertCells(new String[][] {
            {"EXPLAIN INSERT INTO t51 SELECT * FROM v51",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|number of rows inserted|null|null|null ;; "
                + "1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024", ENGINE_ONLY},
            {"INSERT INTO t51 SELECT * FROM v51",
                "2", ENGINE_ONLY},
        });
        assertEngineAnswer(
            "2",
            "INSERT INTO t51 (id, y) SELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) FROM u51");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024",
            "EXPLAIN INSERT INTO t51 (id, y) SELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) FROM u51");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|number of rows "
                + "inserted|null|null|null ;; 1|1|[0]|Insert|TEST_DB.TEST_SCHEMA.T51|null|null|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U51|null|null|1|1|1024",
            "EXPLAIN\nINSERT INTO t51\nSELECT u51.id, (SELECT v FROM u51 x WHERE x.id = u51.id) y FROM u51");
    }

    /** The derived form under WHERE FALSE, LIMIT 0, over one row and over none. */
    @Test
    public void anOuterOfOneRowOrNoneIsPlanned() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE u47 (id INT, v INT)",
                "Table U47 successfully created."},
            {"INSERT INTO u47 VALUES (1, 10), (2, 20)",
                "2"},
            {"CREATE OR REPLACE TABLE w47 (id INT, v INT)",
                "Table W47 successfully created."},
            {"INSERT INTO w47 VALUES (1, 10)",
                "1"},
            {"CREATE OR REPLACE TABLE e47 (id INT, v INT)",
                "Table E47 successfully created."},
        });
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM u47 WHERE u47.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "u47) d WHERE FALSE");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT v FROM u47 WHERE u47.id = d.id) x FROM (SELECT id + 0 AS id FROM u47) d WHERE FALSE",
                ""},
        });
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM u47 WHERE u47.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "u47) d WHERE 1 = 0");
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM u47 WHERE u47.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "u47) d LIMIT 0");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT v FROM u47 WHERE u47.id = d.id) x FROM (SELECT id + 0 AS id FROM u47) d LIMIT 0",
                ""},
        });
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM w47 WHERE w47.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "w47) d");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT v FROM w47 WHERE w47.id = d.id) x FROM (SELECT id + 0 AS id FROM w47) d",
                "1|10"},
        });
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM e47 WHERE e47.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "e47) d");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT v FROM e47 WHERE e47.id = d.id) x FROM (SELECT id + 0 AS id FROM e47) d",
                ""},
        });
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U47.ID, (SELECT v "
                + "FROM u47 x WHERE x.id = u47.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U47|null|ID|1|1|1024",
            "EXPLAIN SELECT u47.id, (SELECT v FROM u47 x WHERE x.id = u47.id) y FROM u47");
        engine.execute("EXPLAIN SELECT d.id, (SELECT v FROM u47 WHERE u47.id = d.id) x FROM (SELECT id + 0 AS id FROM "
            + "u47) d WHERE d.id > 5");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U47.ID + 0, (SELECT "
                + "v FROM w47 WHERE w47.id = d.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U47|null|ID|1|1|1024",
            "EXPLAIN SELECT d.id, (SELECT v FROM w47 WHERE w47.id = d.id) x FROM (SELECT id + 0 AS id FROM u47) d");
        assertEngineAnswer(
            "1|10 ;; 2|null",
            "SELECT d.id, (SELECT v FROM w47 WHERE w47.id = d.id) x FROM (SELECT id + 0 AS id FROM u47) d");
    }

    /** The derived form and its EXPLAIN, as text and over a plain derived relation. */
    @Test
    public void theDerivedFormIsRefusedUnderExplain() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE u42 (id INT, v INT)",
                "Table U42 successfully created."},
            {"INSERT INTO u42 VALUES (1, 10), (2, 20)",
                "2"},
        });
        assertEngineAnswer(
            "1|10 ;; 2|20",
            "SELECT d.id, (SELECT v FROM u42 WHERE u42.id = d.id) x FROM (SELECT id + 0 AS id FROM u42) d");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U42.ID + 0, (SELECT "
                + "v FROM u42 WHERE u42.id = d.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U42|null|ID|1|1|1024",
            "EXPLAIN SELECT d.id, (SELECT v FROM u42 WHERE u42.id = d.id) x FROM (SELECT id + 0 AS id FROM u42) d");
        assertEngineAnswer(
            "GlobalStats: |     partitionsTotal=1 |     partitionsAssigned=1 |     bytesAssigned=1024 | "
                + "Operations: | 1:0     ->Result  U42.ID + 0, (SELECT v FROM u42 WHERE u42.id = d.id)   | 1:1   "
                + "       ->TableScan  TEST_DB.TEST_SCHEMA.U42  ID  {partitionsTotal=1, partitionsAssigned=1, "
                + "bytesAssigned=1024} | ",
            "EXPLAIN USING TEXT SELECT d.id, (SELECT v FROM u42 WHERE u42.id = d.id) x FROM (SELECT id + 0 AS id FROM "
                + "u42) d");
        assertEngineAnswer(
            "1|10 ;; 2|20",
            "SELECT d.id, (SELECT v FROM u42 WHERE u42.id = d.id) x FROM (SELECT id AS id FROM u42) d ORDER BY 1");
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|U42.ID, (SELECT v "
                + "FROM u42 WHERE u42.id = d.id)|null|null|null ;; 1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U42|null"
                + "|ID|1|1|1024",
            "EXPLAIN SELECT d.id, (SELECT v FROM u42 WHERE u42.id = d.id) x FROM (SELECT id AS id FROM u42) d");
        assertCells(new String[][] {
            {"SELECT d.id, (SELECT MAX(v) FROM u42 WHERE u42.id = d.id) x FROM (SELECT id + 0 AS id FROM u42) d ORDER "
                + "BY 1",
                "1|10 ;; 2|20"},
        });
        engine.execute("EXPLAIN SELECT d.id, (SELECT MAX(v) FROM u42 WHERE u42.id = d.id) x FROM (SELECT id + 0 AS id "
            + "FROM u42) d");
    }

    /** The derived form under EXPLAIN inside a CTE, a WHERE, a CREATE TABLE AS and an IN. */
    @Test
    public void theDerivedFormIsAnsweredInsideACteAWhereAndACreate() {
        engine.execute("ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE u46 (id INT, v INT)",
                "Table U46 successfully created."},
            {"INSERT INTO u46 VALUES (1, 10), (2, 20)",
                "2"},
            {"EXPLAIN WITH c AS (SELECT d.id, (SELECT v FROM u46 WHERE u46.id = d.id) x FROM (SELECT id + 0 AS id FROM "
                + "u46) d) SELECT * FROM c",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U46.ID + 0, (SELECT v FROM u46 WHERE u46.id = d.id)|null|null|null ;; "
                + "1|1|[0]|TableScan|TEST_DB.TEST_SCHEMA.U46|null|ID|1|1|1024", ENGINE_ONLY},
            {"EXPLAIN SELECT * FROM (SELECT id + 0 AS id FROM u46) d WHERE (SELECT v FROM u46 WHERE u46.id = d.id) > 0",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U46.ID + 0|null|null|null ;; 1|1|[0]|Filter|null|null|(SELECT v FROM "
                + "u46 WHERE u46.id = d.id) > 0|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U46|null|ID|1"
                + "|1|1024", ENGINE_ONLY},
            {"SELECT * FROM (SELECT id + 0 AS id FROM u46) d WHERE (SELECT v FROM u46 WHERE u46.id = d.id) > 0",
                "1 ;; 2", ENGINE_ONLY},
        });
        assertEngineAnswer(
            "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; 1|0|null|Result|null|null|null|null|null|null "
                + ";; 1|1|[0]|CreateTableAsSelect|null|null|TEST_DB.TEST_SCHEMA.T46|null|null|null ;; "
                + "1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U46|null|ID|1|1|1024",
            "EXPLAIN CREATE TABLE t46 AS SELECT d.id, (SELECT v FROM u46 WHERE u46.id = d.id) x FROM (SELECT id + 0 "
                + "AS id FROM u46) d");
        assertEngineAnswer(
            "Table T46 successfully created.",
            "CREATE TABLE t46 AS SELECT d.id, (SELECT v FROM u46 WHERE u46.id = d.id) x FROM (SELECT id + 0 AS id "
                + "FROM u46) d");
        assertCells(new String[][] {
            {"EXPLAIN SELECT * FROM u46 WHERE id IN (SELECT d.id FROM (SELECT id + 0 AS id FROM u46) d WHERE (SELECT v "
                + "FROM u46 x WHERE x.id = d.id) > 0)",
                "null|null|null|GlobalStats|null|null|null|1|1|1024 ;; "
                + "1|0|null|Result|null|null|U46.ID, U46.V|null|null|null ;; 1|1|[0]|Filter|null|null|U46.ID IN "
                + "(SELECT d.id FROM (SELECT id + 0 AS id FROM u46) d WHERE (SELECT v FROM u46 x WHERE x.id = d.id) "
                + "> 0)|null|null|null ;; 1|2|[1]|TableScan|TEST_DB.TEST_SCHEMA.U46|null|ID, V|1|1|1024", ENGINE_ONLY},
        });
    }
}
