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

package dev.frostlake.ddl;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.ExecutionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for USE DATABASE and USE SCHEMA commands
 */
public class UseCommandsTest extends BaseDatabaseTest {

    /** The first cell a statement answers, as text. */
    private String answerOf(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
    }

    @Test
    public void testUseDatabase() {
        engine.execute("CREATE DATABASE use_test_db");
        final ExecutionResult result = engine.execute("USE DATABASE use_test_db");

        assertTrue(result.isSuccess(), "USE DATABASE should succeed");
        assertEquals("USE_TEST_DB", answerOf("SELECT CURRENT_DATABASE()"));
    }

    @Test
    public void testUseSchema() {
        engine.execute("CREATE SCHEMA use_test_schema");
        final ExecutionResult result = engine.execute("USE SCHEMA use_test_schema");

        assertTrue(result.isSuccess(), "USE SCHEMA should succeed");
        assertEquals("USE_TEST_SCHEMA", answerOf("SELECT CURRENT_SCHEMA()"));
    }

    @Test
    public void testUseDatabaseThenSchema() {
        engine.execute("CREATE DATABASE another_db");
        engine.execute("USE DATABASE another_db");
        engine.execute("CREATE SCHEMA another_schema");
        engine.execute("USE SCHEMA another_schema");

        // Create table in new context
        engine.execute("CREATE TABLE test_table (id INTEGER)");

        assertEquals("ANOTHER_DB.ANOTHER_SCHEMA",
            answerOf("SELECT CURRENT_DATABASE() || '.' || CURRENT_SCHEMA()"));
        assertEquals("0", answerOf("SELECT COUNT(*) FROM another_db.another_schema.test_table"));
    }

    @Test
    public void testSwitchBetweenSchemas() {
        engine.execute("CREATE SCHEMA schema1");
        engine.execute("CREATE SCHEMA schema2");

        engine.execute("USE SCHEMA schema1");
        engine.execute("CREATE TABLE users (id INTEGER)");
        engine.execute("INSERT INTO users VALUES (1)");

        engine.execute("USE SCHEMA schema2");
        engine.execute("CREATE TABLE products (id INTEGER)");
        engine.execute("INSERT INTO products VALUES (2)");

        // Each schema has its own table, and only its own.
        engine.execute("USE SCHEMA schema1");
        assertEquals("1", answerOf("SELECT id FROM users"));
        assertNotFound("SELECT * FROM products");

        engine.execute("USE SCHEMA schema2");
        assertEquals("2", answerOf("SELECT id FROM products"));
        assertNotFound("SELECT * FROM users");
    }

    private void assertNotFound(final String sql) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        });
        assertTrue(refused.getMessage().contains("does not exist or not authorized."), refused.getMessage());
    }
}
