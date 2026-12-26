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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class CTEUpdateDebugTest extends BaseDatabaseTest {
    private static final Logger logger = LoggerFactory.getLogger(CTEUpdateDebugTest.class);

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE test_table (id INTEGER, value VARCHAR)");
        engine.execute("INSERT INTO test_table VALUES (1, 'A')");
        engine.execute("CREATE TABLE target (id INTEGER, value VARCHAR)");
        engine.execute("INSERT INTO target VALUES (1, 'X')");
    }

    @Test
    public void testSimpleUpdate() {
        logger.info("Testing simple UPDATE");
        engine.execute("UPDATE target SET value = 'Y'");
        assertEquals("Y", engine.executeQuery("SELECT value FROM target WHERE id = 1")
            .getRows().get(0).getValue(0).toString());
    }

    @Test
    public void testUpdateWithSubquery() {
        logger.info("Testing UPDATE with subquery");
        engine.execute("UPDATE target SET value = (SELECT value FROM test_table WHERE id = 1)");
        assertEquals("A", engine.executeQuery("SELECT value FROM target WHERE id = 1")
            .getRows().get(0).getValue(0).toString());
    }

    @Test
    public void testUpdateWithCTE() {
        assertRefusedAtTheUpdate("""
            WITH cte AS (
                SELECT value FROM test_table WHERE id = 1
            )
            UPDATE target SET value = (SELECT value FROM cte)
            """);
    }

    @Test
    public void testUpdateWithCTEAndQualifiedColumn() {
        assertRefusedAtTheUpdate("""
            WITH cte AS (
                SELECT id, value FROM test_table WHERE id = 1
            )
            UPDATE target SET value = (SELECT value FROM cte WHERE cte.id = target.id)
            """);
    }

    /** A WITH clause leads no UPDATE, DELETE, INSERT or MERGE: each is a syntax error at its verb, nothing written. */
    @Test
    public void testCteBeforeEveryDmlVerbIsASyntaxError() {
        engine.execute("CREATE TABLE t (id INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 10), (2, 20)");
        final String[][] cells = {
            {"WITH c AS (SELECT 1 id, 99 v) UPDATE t SET v = (SELECT v FROM c WHERE c.id = t.id) WHERE id = 1",
                "30", "UPDATE"},
            {"WITH c AS (SELECT 2 id) DELETE FROM t WHERE id IN (SELECT id FROM c)", "24", "DELETE"},
            {"WITH c AS (SELECT 3 id, 30 v) INSERT INTO t SELECT * FROM c", "30", "INSERT"},
            {"WITH c AS (SELECT 1 id, 5 v) MERGE INTO t USING c ON t.id = c.id WHEN MATCHED THEN UPDATE SET v = c.v",
                "29", "MERGE"},
        };
        for (final String[] cell : cells) {
            assertEquals("SQL compilation error:\nsyntax error line 1 at position " + cell[1] + " unexpected '"
                + cell[2] + "'.", assertThrows(RuntimeException.class, new Executable() {
                    @Override
                    public void execute() {
                        engine.execute(cell[0]);
                    }
                }, cell[0]).getMessage(), cell[0]);
        }
        assertEquals("[[1, 10], [2, 20]]", rowsOf("SELECT * FROM t ORDER BY id"));
    }

    private String rowsOf(final String sql) {
        final StringBuilder rows = new StringBuilder("[");
        for (final Row row : engine.executeQuery(sql).getRows()) {
            rows.append(rows.length() > 1 ? ", " : "").append("[").append(row.getValue(0)).append(", ")
                .append(row.getValue(1)).append("]");
        }
        return rows.append("]").toString();
    }

    /** A WITH clause leads a query only: the statement is refused at its UPDATE and the table keeps its row. */
    private void assertRefusedAtTheUpdate(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        });
        assertEquals("SQL compilation error:\nsyntax error line 4 at position 0 unexpected 'UPDATE'.",
            refused.getMessage());
        assertEquals("X", engine.executeQuery("SELECT value FROM target WHERE id = 1")
            .getRows().get(0).getValue(0).toString());
    }
}
