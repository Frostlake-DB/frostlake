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
