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

import dev.frostlake.BaseJdbcTest;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for CREATE IF NOT EXISTS statements
 */
public class CreateIfNotExistsTest extends BaseJdbcTest {

    /** The one cell a statement answers, as text. */
    private String cell(final String sql) throws SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            final String value = rs.getString(1);
            assertFalse(rs.next(), sql);
            return value;
        }
    }

    /** Asserts a CREATE without IF NOT EXISTS is refused over the object that is there. */
    private void assertAlreadyExists(final String sql, final String name) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(sql);
            }
        });
        assertEquals("SQL compilation error:\nObject '" + name + "' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());
    }

    @Test
    public void testCreateDatabaseIfNotExists() throws SQLException {
        // Create database
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("CREATE DATABASE IF NOT EXISTS test_create_db");
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_DB already exists, statement succeeded.",
            cell("CREATE DATABASE IF NOT EXISTS test_create_db"));

        // Create without IF NOT EXISTS should fail
        assertAlreadyExists("CREATE DATABASE test_create_db", "TEST_CREATE_DB");

        // Cleanup
        statement.execute("DROP DATABASE test_create_db");
    }

    @Test
    public void testCreateSchemaIfNotExists() throws SQLException {
        // Create schema
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("CREATE SCHEMA IF NOT EXISTS test_create_schema");
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_SCHEMA already exists, statement succeeded.",
            cell("CREATE SCHEMA IF NOT EXISTS test_create_schema"));

        // Create without IF NOT EXISTS should fail
        assertAlreadyExists("CREATE SCHEMA test_create_schema", "TEST_CREATE_SCHEMA");

        // Cleanup
        statement.execute("DROP SCHEMA test_create_schema");
    }

    @Test
    public void testCreateTableIfNotExists() throws SQLException {
        // Create table
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE TABLE IF NOT EXISTS test_create_table (id INTEGER, name VARCHAR)"
        );
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_TABLE already exists, statement succeeded.",
            cell("CREATE TABLE IF NOT EXISTS test_create_table (other INTEGER)"));
        assertEquals("2", cell("SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'TEST_CREATE_TABLE'"));

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE TABLE test_create_table (id INTEGER, name VARCHAR)"
        );
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_TABLE' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP TABLE test_create_table");
    }

    @Test
    public void testCreateViewIfNotExists() throws SQLException {
        // Create table first
        statement.execute("CREATE TABLE test_table (id INTEGER, name VARCHAR)");

        // Create view
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE VIEW IF NOT EXISTS test_create_view AS SELECT * FROM test_table"
        );
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_VIEW already exists, statement succeeded.",
            cell("CREATE VIEW IF NOT EXISTS test_create_view AS SELECT 7 AS seven"));
        assertEquals("0", cell("SELECT COUNT(*) FROM test_create_view"));

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE VIEW test_create_view AS SELECT * FROM test_table"
        );
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_VIEW' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP VIEW test_create_view");
    }

    @Test
    public void testCreateFunctionIfNotExists() throws SQLException {
        // Create function
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE FUNCTION IF NOT EXISTS test_create_func(x INTEGER) RETURNS INTEGER AS 'x + 1'"
        );
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_FUNC already exists, statement succeeded.",
            cell("CREATE FUNCTION IF NOT EXISTS test_create_func(x INTEGER) RETURNS INTEGER AS 'x + 100'"));
        assertEquals("6", cell("SELECT test_create_func(5)"));

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE FUNCTION test_create_func(x INTEGER) RETURNS INTEGER AS 'x + 1'"
        );
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_FUNC' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP FUNCTION test_create_func(INTEGER)");
    }

    @Test
    public void testCreateProcedureIfNotExists() throws SQLException {
        // Create procedure
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("""
                CREATE PROCEDURE IF NOT EXISTS test_create_proc(x INTEGER) RETURNS INTEGER AS $$\
                BEGIN RETURN x + 1; END;$$
                """);
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_PROC already exists, statement succeeded.",
            cell("""
                CREATE PROCEDURE IF NOT EXISTS test_create_proc(x INTEGER) RETURNS INTEGER AS $$\
                BEGIN RETURN x + 100; END;$$
                """));
        assertEquals("6", cell("CALL test_create_proc(5)"));

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("""
                CREATE PROCEDURE test_create_proc(x INTEGER) RETURNS INTEGER AS $$\
                BEGIN RETURN x + 1; END;$$
                """);
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_PROC' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP PROCEDURE test_create_proc(INTEGER)");
    }

    @Test
    public void testCreateTaskIfNotExists() throws SQLException {
        // Create task
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("""
                CREATE TASK IF NOT EXISTS test_create_task
                WAREHOUSE = 'compute_wh'
                SCHEDULE = '60 MINUTES'
                AS SELECT 1
                """);
            }
        });

        // Create again should succeed with IF NOT EXISTS
        statement.execute("""
            CREATE TASK IF NOT EXISTS test_create_task
            WAREHOUSE = 'compute_wh'
            SCHEDULE = '30 MINUTES'
            AS SELECT 2
            """);
        // The first definition stands.
        try (ResultSet rs = statement.executeQuery("SHOW TASKS LIKE 'test_create_task'")) {
            assertTrue(rs.next());
            assertEquals("60 MINUTES", rs.getString("schedule"));
            assertEquals("SELECT 1", rs.getString("definition"));
            assertFalse(rs.next());
        }

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("""
                CREATE TASK test_create_task
                WAREHOUSE = 'compute_wh'
                SCHEDULE = '60 MINUTES'
                AS SELECT 1
                """);
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_TASK' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP TASK test_create_task");
    }

    @Test
    public void testCreateStreamIfNotExists() throws SQLException {
        // Create table first
        statement.execute("CREATE TABLE test_stream_table (id INTEGER, name VARCHAR)");

        // Create stream
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE STREAM IF NOT EXISTS test_create_stream ON TABLE test_stream_table"
        );
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_STREAM already exists, statement succeeded.",
            cell("CREATE STREAM IF NOT EXISTS test_create_stream ON TABLE test_stream_table"));

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE STREAM test_create_stream ON TABLE test_stream_table"
        );
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_STREAM' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP STREAM test_create_stream");
    }

    @Test
    public void testCreateWarehouseIfNotExists() throws SQLException {
        // Create warehouse
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("CREATE WAREHOUSE IF NOT EXISTS test_create_wh");
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_WH already exists, statement succeeded.",
            cell("CREATE WAREHOUSE IF NOT EXISTS test_create_wh"));

        // Create without IF NOT EXISTS should fail
        assertAlreadyExists("CREATE WAREHOUSE test_create_wh", "TEST_CREATE_WH");

        // Cleanup
        statement.execute("DROP WAREHOUSE test_create_wh");
    }

    @Test
    public void testCreateStageIfNotExists() throws SQLException {
        // Create stage
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE STAGE IF NOT EXISTS test_create_stage URL = 's3://bucket/path'"
        );
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_STAGE already exists, statement succeeded.",
            cell("CREATE STAGE IF NOT EXISTS test_create_stage URL = 's3://bucket/path'"));

        // Create without IF NOT EXISTS should fail
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(
                "CREATE STAGE test_create_stage URL = 's3://bucket/path'"
        );
            }
        });
        assertEquals("SQL compilation error:\nObject 'TEST_CREATE_STAGE' already exists.", refused.getMessage());
        assertEquals(2002, refused.getErrorCode());

        // Cleanup
        statement.execute("DROP STAGE test_create_stage");
    }

    @Test
    public void testCreateUserIfNotExists() throws SQLException {
        // Create user
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("CREATE USER IF NOT EXISTS test_create_user");
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_USER already exists, statement succeeded.",
            cell("CREATE USER IF NOT EXISTS test_create_user"));

        // Create without IF NOT EXISTS should fail
        assertAlreadyExists("CREATE USER test_create_user", "TEST_CREATE_USER");

        // Cleanup
        statement.execute("DROP USER test_create_user");
    }

    @Test
    public void testCreateRoleIfNotExists() throws SQLException {
        // Create role
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute("CREATE ROLE IF NOT EXISTS test_create_role");
            }
        });

        // Create again should succeed with IF NOT EXISTS
        assertEquals("TEST_CREATE_ROLE already exists, statement succeeded.",
            cell("CREATE ROLE IF NOT EXISTS test_create_role"));

        // Create without IF NOT EXISTS should fail
        assertAlreadyExists("CREATE ROLE test_create_role", "TEST_CREATE_ROLE");

        // Cleanup
        statement.execute("DROP ROLE test_create_role");
    }

    @Test
    public void testIdempotentSetup() throws SQLException {
        // Test that setup scripts can be run multiple times
        final String setupScript = """
                CREATE DATABASE IF NOT EXISTS app_db;
                CREATE SCHEMA IF NOT EXISTS app_db.app_schema;
                CREATE TABLE IF NOT EXISTS users (id INTEGER, name VARCHAR);
                CREATE VIEW IF NOT EXISTS active_users AS SELECT * FROM users;
                """;

        // Run setup script first time
        for (final String sqlLine : setupScript.split(";")) {
            final String sql = sqlLine.trim();
            if (!sql.isEmpty()) {
                assertDoesNotThrow(new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        statement.execute(sql);
                    }
                });
            }
        }

        statement.execute("INSERT INTO users VALUES (1, 'Ann')");

        // Run setup script second time - should succeed
        for (final String sqlLine : setupScript.split(";")) {
            final String sql = sqlLine.trim();
            if (!sql.isEmpty()) {
                assertDoesNotThrow(new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        statement.execute(sql);
                    }
                });
            }
        }

        assertEquals("Ann", cell("SELECT name FROM active_users"));

        // Cleanup
        statement.execute("DROP VIEW active_users");
        statement.execute("DROP TABLE users");
        statement.execute("DROP SCHEMA app_db.app_schema");
        statement.execute("DROP DATABASE app_db");
    }

    @Test
    public void testCreateAndDropWithIfClauses() throws SQLException {
        // Test combination of IF NOT EXISTS and IF EXISTS

        // Initial create
        statement.execute("CREATE TABLE IF NOT EXISTS test_table (id INTEGER)");

        // Drop and recreate idempotently
        statement.execute("INSERT INTO test_table VALUES (1)");
        statement.execute("DROP TABLE IF EXISTS test_table");
        statement.execute("CREATE TABLE IF NOT EXISTS test_table (id INTEGER)");

        // The table is there anew, without the dropped one's row
        final ResultSet rs = statement.executeQuery("SELECT COUNT(*) as cnt FROM test_table");
        assertTrue(rs.next());
        assertEquals(0, rs.getInt("cnt"));
        rs.close();

        // Drop multiple times
        statement.execute("DROP TABLE IF EXISTS test_table");
        statement.execute("DROP TABLE IF EXISTS test_table");

        // Recreate multiple times
        statement.execute("CREATE TABLE IF NOT EXISTS test_table (id INTEGER)");
        statement.execute("CREATE TABLE IF NOT EXISTS test_table (id INTEGER)");

        // Final cleanup
        statement.execute("DROP TABLE test_table");
    }
}
