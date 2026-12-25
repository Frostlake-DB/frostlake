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

/**
 * A correlated scalar subquery written among the arguments of a SQL function is computed for each outer row and passed
 * to the function - under a built-in call, a CASE, a cast or an operator too, in every clause, in DML and in a table
 * function's arguments, one subquery or several. An aggregate of the outer row alone among the arguments stays refused,
 * the refusal naming the function as it is stored and giving no place, and a subquery in the ordering key of a window a
 * QUALIFY reads stays refused at its place. The cells asserted as the engine's answer are its own; every other cell is
 * live-verified.
 */
@AnyCorrelatedSubqueries
public class SqlFunctionArgumentSubqueryTest extends MeasuredCellsTestSupport {

    @Test
    public void theFunctionIsNamed() {
        engine.execute(
            "CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute(
            "INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute(
            "CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute(
            "INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f1(x INT) RETURNS INT AS 'x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f2(x INT, y INT) RETURNS INT AS 'x + y'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION \"f3\"(x INT) RETURNS INT AS 'x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION fs(x VARCHAR) RETURNS VARCHAR AS 'x || ''!'''");
        engine.execute(
            "CREATE OR REPLACE FUNCTION ft(x INT) RETURNS TABLE (y INT) AS 'SELECT x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION fq(x INT) RETURNS INT AS 'SELECT MAX(v) + x FROM g'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f0() RETURNS INT AS '1'");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65 ;; 67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT ABS(f1((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1(ABS((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("67 ;; 69",
            "SELECT f1(f1((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f2(1, (SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f2((SELECT MAX(fz.id + g.v) FROM g), 1) FROM fz");
        assertEngineAnswer("120 ;; 124",
            "SELECT f2((SELECT MAX(fz.id + g.v) FROM g), (SELECT MIN(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT \"f3\"((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65! ;; 67!",
            "SELECT fs((SELECT MAX(fz.id + g.v) FROM g)::VARCHAR) FROM fz");
        assertEngineAnswer("125 ;; 127",
            "SELECT fq((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT test_schema.f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT test_db.test_schema.f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT F1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("-64 ;; -66",
            "SELECT f1(-(SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("67 ;; 69",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g) + 1) FROM fz");
        assertEngineAnswer("66 ;; null",
            "SELECT f1(CASE WHEN b THEN (SELECT MAX(fz.id + g.v) FROM g) END) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1(x => (SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("67 ;; 69",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) + 1 FROM fz");
        assertEngineAnswer("5|66 ;; 7|68",
            "SELECT id, f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz WHERE f1((SELECT MAX(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz ORDER BY f1((SELECT MAX(fz.id + g.v) FROM g))");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz GROUP BY id HAVING f1((SELECT MAX(fz.id + g.v) FROM g)) > 0");
        assertAnswer(
            "REFUSED SQL compilation error: error line 1 at position 18 | found QUALIFY clause but no window "
                + "function.",
            "SELECT id FROM fz QUALIFY f1((SELECT MAX(fz.id + g.v) FROM g)) > 0");
        assertAnswer(
            "51 ;; null",
            "SELECT f1((SELECT MAX(g.v) FROM g WHERE g.id = fz.id)) FROM fz ORDER BY 1");
        assertAnswer(
            "61 ;; 61",
            "SELECT f1((SELECT MAX(g.v) FROM g)) FROM fz");
        assertEngineAnswer("51 ;; null",
            "SELECT f1((SELECT g.v FROM g WHERE g.id = fz.id)) FROM fz ORDER BY 1");
        assertAnswer(
            "1 ;; 2",
            "SELECT f1((SELECT COUNT(*) FROM g WHERE g.id > fz.id)) FROM fz ORDER BY 1");
        assertEngineAnswer("61 ;; null",
            "SELECT f1((SELECT v FROM g WHERE g.id > fz.id LIMIT 1)) FROM fz");
        assertEngineAnswer("60 ;; null",
            "SELECT ABS((SELECT v FROM g WHERE g.id > fz.id LIMIT 1)) FROM fz");
        assertAnswer(
            "REFUSED SQL compilation error: error line 1 at position 45 | invalid identifier 'NOSUCH'",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)), nosuch FROM fz");
        assertAnswer(
            "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'NOSUCH'",
            "SELECT nosuch, f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("5|true|66 ;; 7|false|68",
            "SELECT * FROM fz, TABLE(ft((SELECT MAX(fz.id + g.v) FROM g)))");
        assertAnswer(
            "REFUSED SQL compilation error: | Unknown function NOSUCHFN.",
            "SELECT nosuchfn((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g))::VARCHAR FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT COALESCE(f1((SELECT MAX(fz.id + g.v) FROM g)), 0) FROM fz");
        assertEngineAnswer("134",
            "SELECT SUM(f1((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("133",
            "SELECT f1(SUM((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT (SELECT f1((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("66",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) AS c FROM fz WHERE id = 5");
        assertAnswer(
            "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated inside Function "
                + "object: F1",
            "SELECT f1((SELECT MAX(fz.id) FROM g)) FROM fz");
        assertAnswer(
            "66 ;; 68",
            "SELECT f1((SELECT fz.id + MAX(g.v) FROM g)) FROM fz ORDER BY 1");
        assertEngineAnswer("131 ;; 135",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) + f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("131 ;; 135",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) + ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("2|65 ;; 2|67",
            "SELECT f1(1), ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66|65 ;; 68|67",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)), ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65|66 ;; 67|68",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)), f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1(\n  (SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT\n  f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(z.id + g.v) FROM g)) FROM fz AS z");
        assertEngineAnswer("66 ;; 1",
            "SELECT f1(IFF(b, (SELECT MAX(fz.id + g.v) FROM g), 0)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1(COALESCE((SELECT MAX(fz.id + g.v) FROM g), 0)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)::INT) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1(CAST((SELECT MAX(fz.id + g.v) FROM g) AS INT)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1(((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT f0() + (SELECT MAX(fz.id + g.v) FROM g) FROM fz");
        assertEngineAnswer("71 ;; 75",
            "SELECT f1(id) + (SELECT MAX(fz.id + g.v) FROM g) FROM fz");
        assertEngineAnswer("6|65 ;; 8|67",
            "SELECT f1(id), (SELECT MAX(fz.id + g.v) FROM g) FROM fz");
        assertAnswer(
            "REFUSED SQL compilation error: error line 1 at position 7 | Invalid argument types for function "
                + "'F1': (BOOLEAN)",
            "SELECT f1(id IN (SELECT fz.id + g.v FROM g)) FROM fz");
        assertEngineAnswer("111 ;; null",
            "SELECT f1((SELECT g.v FROM g WHERE g.id = fz.id) + (SELECT MAX(g.v) FROM g)) FROM fz ORDER BY 1");
        assertEngineAnswer("66 ;; 68",
            "SELECT ABS(f2(1, ABS((SELECT MAX(fz.id + g.v) FROM g)))) FROM fz");
        assertEngineAnswer("68 ;; 70",
            "SELECT f2(f1(1), f1((SELECT MAX(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("67 ;; 69",
            "SELECT f2(f1((SELECT MAX(fz.id + g.v) FROM g)), f0()) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT * FROM (SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) AS c FROM fz)");
        assertEngineAnswer("66 ;; 68",
            "WITH c AS (SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) AS c FROM fz) SELECT * FROM c");
        assertEngineAnswer("66 ;; 68 ;; 1",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz UNION ALL SELECT 1");
        assertEngineAnswer("1 ;; 66 ;; 68",
            "SELECT 1 UNION ALL SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
    }

    @Test
    public void inDataChangingStatements() {
        engine.execute(
            "CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute(
            "INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute(
            "CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute(
            "INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f1(x INT) RETURNS INT AS 'x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f2(x INT, y INT) RETURNS INT AS 'x + y'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION \"f3\"(x INT) RETURNS INT AS 'x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION fs(x VARCHAR) RETURNS VARCHAR AS 'x || ''!'''");
        engine.execute(
            "CREATE OR REPLACE FUNCTION ft(x INT) RETURNS TABLE (y INT) AS 'SELECT x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION fq(x INT) RETURNS INT AS 'SELECT MAX(v) + x FROM g'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f0() RETURNS INT AS '1'");
        assertEngineAnswer("2|0",
            "UPDATE fz SET id = f1((SELECT MAX(fz.id + g.v) FROM g))");
        assertEngineAnswer("2",
            "DELETE FROM fz WHERE f1((SELECT MAX(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("0",
            "INSERT INTO g SELECT id, f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertAnswer(
            "View V1 successfully created.",
            "CREATE OR REPLACE VIEW v1 AS SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) AS c FROM fz");
    }

    @Test
    public void ofSeveralTheLastIsReported() {
        engine.execute(
            "CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute(
            "INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute(
            "CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute(
            "INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f1(x INT) RETURNS INT AS 'x + 1'");
        engine.execute(
            "CREATE OR REPLACE FUNCTION f2(x INT, y INT) RETURNS INT AS 'x + y'");
        assertEngineAnswer("65|55 ;; 67|57",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)), ABS((SELECT MIN(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("120 ;; 124",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) + ABS((SELECT MIN(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65|55|65 ;; 67|57|67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)), ABS((SELECT MIN(fz.id + g.v) FROM g)), ABS((SELECT "
                + "MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66|56 ;; 68|58",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)), f2(1, (SELECT MIN(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("56|66 ;; 58|68",
            "SELECT f2(1, (SELECT MIN(fz.id + g.v) FROM g)), f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65 ;; 67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz WHERE ABS((SELECT MIN(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz WHERE ABS((SELECT MIN(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("65 ;; 67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz WHERE f1((SELECT MIN(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("66|55|66 ;; 68|57|68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)), ABS((SELECT MIN(fz.id + g.v) FROM g)), f2(1, (SELECT "
                + "MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65|56|65 ;; 67|58|67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)), f1((SELECT MIN(fz.id + g.v) FROM g)), ABS((SELECT "
                + "MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz WHERE ABS((SELECT MAX(fz.id + g.v) FROM g)) > 0 AND ABS((SELECT MIN(fz.id + g.v) "
                + "FROM g)) > 0");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz WHERE f1((SELECT MAX(fz.id + g.v) FROM g)) > 0 AND ABS((SELECT MIN(fz.id + g.v) "
                + "FROM g)) > 0");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz WHERE ABS((SELECT MAX(fz.id + g.v) FROM g)) > 0 AND f1((SELECT MIN(fz.id + g.v) "
                + "FROM g)) > 0");
        assertEngineAnswer("65|55 ;; 67|57",
            "SELECT (SELECT MAX(fz.id + g.v) FROM g), (SELECT MIN(fz.id + g.v) FROM g) FROM fz");
        assertEngineAnswer("120 ;; 124",
            "SELECT (SELECT MAX(fz.id + g.v) FROM g) + (SELECT MIN(fz.id + g.v) FROM g) FROM fz");
        assertEngineAnswer("65 ;; 67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz ORDER BY ABS((SELECT MIN(fz.id + g.v) FROM g))");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz ORDER BY ABS((SELECT MIN(fz.id + g.v) FROM g))");
        assertEngineAnswer("65 ;; 67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz ORDER BY f1((SELECT MIN(fz.id + g.v) FROM g))");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz GROUP BY id HAVING ABS((SELECT MAX(fz.id + g.v) FROM g)) > 0 AND f1((SELECT "
                + "MIN(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("5 ;; 7",
            "SELECT id FROM fz GROUP BY id HAVING f1((SELECT MAX(fz.id + g.v) FROM g)) > 0 AND ABS((SELECT "
                + "MIN(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("60|65 ;; null|67",
            "SELECT (SELECT v FROM g WHERE g.id > fz.id LIMIT 1), ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("60|66 ;; null|68",
            "SELECT (SELECT v FROM g WHERE g.id > fz.id LIMIT 1), f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("65|55 ;; 67|57",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)), ABS((SELECT MIN(fz.id + g.v) FROM g)) FROM fz WHERE "
                + "ABS((SELECT MAX(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("66 ;; 68",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz WHERE f2(1, (SELECT MIN(fz.id + g.v) FROM g)) > 0");
        assertEngineAnswer("65 ;; 67",
            "SELECT GREATEST((SELECT MAX(fz.id + g.v) FROM g), (SELECT MIN(fz.id + g.v) FROM g)) FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT GREATEST(f1((SELECT MAX(fz.id + g.v) FROM g)), ABS((SELECT MIN(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("65 ;; 67",
            "SELECT GREATEST(ABS((SELECT MAX(fz.id + g.v) FROM g)), f1((SELECT MIN(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("120 ;; 124",
            "SELECT f2((SELECT MAX(fz.id + g.v) FROM g), ABS((SELECT MIN(fz.id + g.v) FROM g))) FROM fz");
        assertEngineAnswer("65|56|65 ;; 67|58|67",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) AS a, f1((SELECT MIN(fz.id + g.v) FROM g)) AS b, "
                + "(SELECT MAX(fz.id + g.v) FROM g) AS c FROM fz");
        assertEngineAnswer("66 ;; 68",
            "SELECT CASE WHEN id > 0 THEN f1((SELECT MAX(fz.id + g.v) FROM g)) ELSE ABS((SELECT MIN(fz.id + g.v) "
                + "FROM g)) END FROM fz");
        assertEngineAnswer("65 ;; 67",
            "SELECT CASE WHEN id > 0 THEN ABS((SELECT MAX(fz.id + g.v) FROM g)) ELSE f1((SELECT MIN(fz.id + g.v) "
                + "FROM g)) END FROM fz");
        assertEngineAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
            + "1, position 93",
            "SELECT f1((SELECT MAX(fz.id + g.v) FROM g)) FROM fz QUALIFY ROW_NUMBER() OVER (ORDER BY ABS((SELECT "
                + "MIN(fz.id + g.v) FROM g))) = 1");
        assertEngineAnswer("REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
            + "1, position 93",
            "SELECT ABS((SELECT MAX(fz.id + g.v) FROM g)) FROM fz QUALIFY ROW_NUMBER() OVER (ORDER BY f1((SELECT "
                + "MIN(fz.id + g.v) FROM g))) = 1");
        assertAnswer(
            "6",
            "SELECT f1(id) FROM fz WHERE id IN (SELECT g.id FROM g WHERE f1((SELECT MAX(g.id + g.v) FROM g)) > 0)");
    }
}
