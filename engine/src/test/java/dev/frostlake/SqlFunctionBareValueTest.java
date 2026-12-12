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
package dev.frostlake;

import dev.frostlake.executor.BareValueBodies;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A SQL function whose body is a query selecting one value and reading nothing answers what the value's
 * expression answers, for each call; any other query body is run as the query it is.
 */
public class SqlFunctionBareValueTest extends BaseDatabaseTest {

    private String one(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValues().get(0));
    }

    @Test
    public void aBodyOfOneValueIsToldFromEveryOtherQuery() {
        assertEquals("a + 1", BareValueBodies.valueOf("SELECT a + 1", engine.getFunctionRegistry()));
        assertEquals("CASE WHEN a > 1 THEN 'x' ELSE 'y' END",
            BareValueBodies.valueOf("SELECT CASE WHEN a > 1 THEN 'x' ELSE 'y' END AS v;",
                engine.getFunctionRegistry()));
        final String[] others = {
            "SELECT a FROM t", "SELECT a WHERE a > 1", "SELECT a, b", "SELECT *", "SELECT DISTINCT a",
            "SELECT MAX(a)", "SELECT COUNT(*)", "SELECT (SELECT 1)", "SELECT a UNION ALL SELECT a",
            "SELECT a ORDER BY 1", "SELECT a LIMIT 1", "WITH c AS (SELECT a AS x) SELECT x FROM c",
            "(SELECT a)", "SELECT SUM(a) OVER ()", "SELECT a GROUP BY a", "SELECT a HAVING a > 1",
            "SELECT TOP 1 a", "SELECT a QUALIFY a > 1",
        };
        for (final String other : others) {
            assertNull(BareValueBodies.valueOf(other, engine.getFunctionRegistry()), other);
        }
    }

    @Test
    public void aValueBodyAnswersForEachRowThatCallsIt() {
        engine.execute("CREATE TABLE t (k INT, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1, 'a'), (2, NULL), (3, 'c')");
        engine.execute("CREATE FUNCTION plus(a INT) RETURNS INT AS $$ SELECT a + 1 $$");
        engine.execute("CREATE FUNCTION kind(a INT, s VARCHAR) RETURNS VARCHAR AS $$ SELECT CASE "
            + "WHEN s IS NULL THEN 'none' WHEN a > 2 THEN UPPER(s) || '!' ELSE s END AS v $$");
        engine.execute("CREATE FUNCTION packed(a INT, s VARCHAR) RETURNS OBJECT AS $$ "
            + "SELECT OBJECT_CONSTRUCT_KEEP_NULL('k', a, 's', s, 'twice', plus(a) * 2) $$");
        engine.execute("CREATE FUNCTION fixed() RETURNS NUMBER(10, 2) AS $$ SELECT 1.239 $$");
        assertEquals("9", one("SELECT SUM(plus(k)) FROM t"));
        assertEquals("a,none,C!", one("SELECT LISTAGG(kind(k, s), ',') WITHIN GROUP (ORDER BY k) FROM t"));
        assertEquals("8", one("SELECT packed(k, s):twice FROM t WHERE k = 3"));
        assertTrue(one("SELECT packed(k, s):s FROM t WHERE k = 2").contains("null"));
        engine.execute("CREATE FUNCTION fixedRows() RETURNS NUMBER(10, 2) AS $$ SELECT 1.239 FROM (SELECT 1) $$");
        assertEquals(one("SELECT fixedRows()"), one("SELECT fixed()"));
        assertNull(engine.executeQuery("SELECT plus(NULL)").getRows().get(0).getValues().get(0));
    }

    @Test
    public void aValueThatIsRefusedIsRefusedAsItsQueryRefusesIt() {
        engine.execute("CREATE FUNCTION over(a INT) RETURNS NUMBER AS $$ SELECT 10 / a $$");
        engine.execute("CREATE FUNCTION overRows(a INT) RETURNS NUMBER AS $$ SELECT 10 / a FROM (SELECT 1) $$");
        assertEquals("5.000000", one("SELECT over(2)"));
        final RuntimeException value = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT over(0)");
            }
        });
        final RuntimeException rows = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT overRows(0)");
            }
        });
        assertEquals(rows.getMessage(), value.getMessage());
    }

    @Test
    public void aQueryThatReadsOrFiltersIsRunAsAQuery() {
        engine.execute("CREATE TABLE t (k INT)");
        engine.execute("INSERT INTO t VALUES (1), (2), (3)");
        engine.execute("CREATE FUNCTION most() RETURNS INT AS $$ SELECT MAX(k) FROM t $$");
        engine.execute("CREATE FUNCTION kept(a INT) RETURNS INT AS $$ SELECT a WHERE a > 5 $$");
        engine.execute("CREATE FUNCTION nested(a INT) RETURNS INT AS $$ SELECT (SELECT COUNT(*) FROM t WHERE k <= a) $$");
        engine.execute("CREATE FUNCTION chained(a INT) RETURNS INT AS $$ WITH c AS (SELECT a * 2 AS d) SELECT d + 1 FROM c $$");
        assertEquals("3", one("SELECT most()"));
        assertNull(engine.executeQuery("SELECT kept(1)").getRows().get(0).getValues().get(0));
        assertEquals("7", one("SELECT kept(7)"));
        assertEquals("2", one("SELECT nested(2)"));
        assertEquals("9", one("SELECT chained(4)"));
    }
}
