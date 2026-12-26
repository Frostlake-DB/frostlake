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

package dev.frostlake.udf;

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Refusals a SQL function's or a view's body meets at CREATE (live-verified): a query body with a FROM right after
 * its FROM is refused at its first word; a window an expression body compiles no plan for, and a DISTINCT a query
 * body's window orders, are the function's compilation failing; a view's window refusal is placed in the CREATE.
 */
public class SqlUdfBodyWindowRefusalTest extends BaseDatabaseTest {

    @BeforeEach
    public void table() {
        engine.execute("CREATE TABLE t (a INT)");
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage();
    }

    @Test
    public void aFromAfterTheFromIsRefusedAtTheFirstWord() {
        assertEquals("Compilation of SQL UDF failed: SQL compilation error:\n"
            + "syntax error line 1 at position 1 unexpected 'SELECT'.",
            refusal("CREATE FUNCTION f1(y INT) RETURNS TABLE (y INT) AS 'SELECT y FROM FROM'"));
        assertEquals("Compilation of SQL UDF failed: SQL compilation error:\n"
            + "syntax error line 1 at position 2 unexpected 'SELECT'.",
            refusal("CREATE FUNCTION f1b(y INT) RETURNS TABLE (y INT) AS ' SELECT y FROM FROM'"));
    }

    @Test
    public void anExpressionBodysUnplannedWindow() {
        assertEquals("Compilation of SQL UDF failed: SQL compilation error: "
            + "error line 1 at position 11\nCumulative window frame unsupported for function MEDIAN",
            refusal("CREATE FUNCTION f2(y INT) RETURNS INT AS 'MEDIAN(y) OVER (ORDER BY y)'"));
    }

    @Test
    public void aQueryBodysOrderedDistinct() {
        assertEquals("Compilation of SQL UDF failed: SQL compilation error: "
            + "error line 1 at position 28\ndistinct cannot be used with a window frame or an order.",
            refusal("CREATE FUNCTION f3() RETURNS TABLE (x VARCHAR) AS "
                + "'SELECT LISTAGG(DISTINCT a) OVER (ORDER BY a) FROM t'"));
    }

    @Test
    public void aViewsWindowRefusalIsPlacedInTheCreate() {
        assertEquals("SQL compilation error: error line 1 at position 46\n"
            + "Cumulative window frame unsupported for function MEDIAN",
            refusal("CREATE OR REPLACE VIEW v1 AS SELECT MEDIAN(a) OVER (ORDER BY a) AS x FROM t"));
    }
}
