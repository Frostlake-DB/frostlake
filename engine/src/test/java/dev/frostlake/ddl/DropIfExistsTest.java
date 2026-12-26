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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for DROP IF EXISTS statements
 */
public class DropIfExistsTest extends BaseJdbcTest {

    /** The one cell a statement answers, as text. */
    private String cell(final String sql) throws SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            assertTrue(rs.next(), sql);
            final String value = rs.getString(1);
            assertFalse(rs.next(), sql);
            return value;
        }
    }

    /** Asserts a statement is refused because what it names is not there. */
    private void assertMissing(final String sql) {
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                statement.execute(sql);
            }
        });
        assertTrue(refused.getMessage().contains("does not exist or not authorized."), sql + " => " + refused.getMessage());
        assertEquals(2003, refused.getErrorCode(), sql);
    }

    @Test
    public void testDropDatabaseIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_DB already dropped).",
            cell("DROP DATABASE IF EXISTS nonexistent_db"));
        statement.execute("CREATE DATABASE test_drop_db");
        assertEquals("TEST_DROP_DB successfully dropped.", cell("DROP DATABASE IF EXISTS test_drop_db"));
        assertEquals("Drop statement executed successfully (TEST_DROP_DB already dropped).",
            cell("DROP DATABASE IF EXISTS test_drop_db"));
        assertMissing("DROP DATABASE test_drop_db");
    }

    @Test
    public void testDropSchemaIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_SCHEMA already dropped).",
            cell("DROP SCHEMA IF EXISTS nonexistent_schema"));
        statement.execute("CREATE SCHEMA test_drop_schema");
        assertEquals("TEST_DROP_SCHEMA successfully dropped.", cell("DROP SCHEMA IF EXISTS test_drop_schema"));
        assertEquals("Drop statement executed successfully (TEST_DROP_SCHEMA already dropped).",
            cell("DROP SCHEMA IF EXISTS test_drop_schema"));
        assertMissing("DROP SCHEMA test_drop_schema");
    }

    @Test
    public void testDropTableIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_TABLE already dropped).",
            cell("DROP TABLE IF EXISTS nonexistent_table"));
        statement.execute("CREATE TABLE test_drop_table (id INTEGER, name VARCHAR)");
        assertEquals("TEST_DROP_TABLE successfully dropped.", cell("DROP TABLE IF EXISTS test_drop_table"));
        assertEquals("Drop statement executed successfully (TEST_DROP_TABLE already dropped).",
            cell("DROP TABLE IF EXISTS test_drop_table"));
        assertMissing("DROP TABLE test_drop_table");
    }

    @Test
    public void testDropViewIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_VIEW already dropped).",
            cell("DROP VIEW IF EXISTS nonexistent_view"));
        statement.execute("CREATE TABLE test_table (id INTEGER, name VARCHAR)");
        statement.execute("CREATE VIEW test_drop_view AS SELECT * FROM test_table");
        assertEquals("TEST_DROP_VIEW successfully dropped.", cell("DROP VIEW IF EXISTS test_drop_view"));
        assertEquals("Drop statement executed successfully (TEST_DROP_VIEW already dropped).",
            cell("DROP VIEW IF EXISTS test_drop_view"));
        assertMissing("DROP VIEW test_drop_view");
    }

    @Test
    public void testDropFunctionIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_FUNC already dropped).",
            cell("DROP FUNCTION IF EXISTS nonexistent_func()"));
        statement.execute("CREATE FUNCTION test_drop_func(x INTEGER) RETURNS INTEGER AS 'x + 1'");
        assertEquals("TEST_DROP_FUNC successfully dropped.", cell("DROP FUNCTION IF EXISTS test_drop_func(INTEGER)"));
        assertEquals("Drop statement executed successfully (TEST_DROP_FUNC already dropped).",
            cell("DROP FUNCTION IF EXISTS test_drop_func(INTEGER)"));
        assertMissing("DROP FUNCTION test_drop_func(INTEGER)");
    }

    @Test
    public void testDropProcedureIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_PROC already dropped).",
            cell("DROP PROCEDURE IF EXISTS nonexistent_proc()"));
        statement.execute("""
                CREATE PROCEDURE test_drop_proc(x INTEGER) RETURNS INTEGER AS $$\
                BEGIN RETURN x + 1; END;$$
                """);
        assertEquals("TEST_DROP_PROC successfully dropped.", cell("DROP PROCEDURE IF EXISTS test_drop_proc(INTEGER)"));
        assertEquals("Drop statement executed successfully (TEST_DROP_PROC already dropped).",
            cell("DROP PROCEDURE IF EXISTS test_drop_proc(INTEGER)"));
        assertMissing("DROP PROCEDURE test_drop_proc(INTEGER)");
    }

    @Test
    public void testDropTaskIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_TASK already dropped).",
            cell("DROP TASK IF EXISTS nonexistent_task"));
        statement.execute("""
                CREATE TASK test_drop_task
                WAREHOUSE = 'compute_wh'
                SCHEDULE = '60 MINUTES'
                AS SELECT 1
                """);
        assertEquals("TEST_DROP_TASK successfully dropped.", cell("DROP TASK IF EXISTS test_drop_task"));
        assertEquals("Drop statement executed successfully (TEST_DROP_TASK already dropped).",
            cell("DROP TASK IF EXISTS test_drop_task"));
        assertMissing("DROP TASK test_drop_task");
    }

    @Test
    public void testDropStreamIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_STREAM already dropped).",
            cell("DROP STREAM IF EXISTS nonexistent_stream"));
        statement.execute("CREATE TABLE test_stream_table (id INTEGER, name VARCHAR)");
        statement.execute("CREATE STREAM test_drop_stream ON TABLE test_stream_table");
        assertEquals("TEST_DROP_STREAM successfully dropped.", cell("DROP STREAM IF EXISTS test_drop_stream"));
        assertEquals("Drop statement executed successfully (TEST_DROP_STREAM already dropped).",
            cell("DROP STREAM IF EXISTS test_drop_stream"));
        assertMissing("DROP STREAM test_drop_stream");
    }

    @Test
    public void testDropPipeIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_PIPE already dropped).",
            cell("DROP PIPE IF EXISTS nonexistent_pipe"));
        statement.execute("CREATE TABLE test_pipe_table (id INTEGER)");
        statement.execute("CREATE STAGE test_pipe_stage");
        statement.execute("CREATE PIPE test_drop_pipe AS COPY INTO test_pipe_table FROM @test_pipe_stage");
        assertEquals("TEST_DROP_PIPE successfully dropped.", cell("DROP PIPE IF EXISTS test_drop_pipe"));
        try (ResultSet rs = statement.executeQuery("SHOW PIPES LIKE 'TEST_DROP_PIPE'")) {
            assertFalse(rs.next(), "the pipe is gone");
        }
        assertEquals("Drop statement executed successfully (TEST_DROP_PIPE already dropped).",
            cell("DROP PIPE IF EXISTS test_drop_pipe"));
        assertMissing("DROP PIPE test_drop_pipe");
    }

    @Test
    public void testDropWarehouseIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_WH already dropped).",
            cell("DROP WAREHOUSE IF EXISTS nonexistent_wh"));
        statement.execute("CREATE WAREHOUSE test_drop_wh");
        assertEquals("TEST_DROP_WH successfully dropped.", cell("DROP WAREHOUSE IF EXISTS test_drop_wh"));
        assertEquals("Drop statement executed successfully (TEST_DROP_WH already dropped).",
            cell("DROP WAREHOUSE IF EXISTS test_drop_wh"));
        assertMissing("DROP WAREHOUSE test_drop_wh");
    }

    @Test
    public void testDropStageIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_STAGE already dropped).",
            cell("DROP STAGE IF EXISTS nonexistent_stage"));
        statement.execute("CREATE STAGE test_drop_stage URL = 's3://bucket/path'");
        assertEquals("TEST_DROP_STAGE successfully dropped.", cell("DROP STAGE IF EXISTS test_drop_stage"));
        assertEquals("Drop statement executed successfully (TEST_DROP_STAGE already dropped).",
            cell("DROP STAGE IF EXISTS test_drop_stage"));
        assertMissing("DROP STAGE test_drop_stage");
    }

    @Test
    public void testDropUserIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_USER already dropped).",
            cell("DROP USER IF EXISTS nonexistent_user"));
        statement.execute("CREATE USER test_drop_user");
        assertEquals("TEST_DROP_USER successfully dropped.", cell("DROP USER IF EXISTS test_drop_user"));
        assertEquals("Drop statement executed successfully (TEST_DROP_USER already dropped).",
            cell("DROP USER IF EXISTS test_drop_user"));
        assertMissing("DROP USER test_drop_user");
    }

    @Test
    public void testDropRoleIfExists() throws SQLException {
        assertEquals("Drop statement executed successfully (NONEXISTENT_ROLE already dropped).",
            cell("DROP ROLE IF EXISTS nonexistent_role"));
        statement.execute("CREATE ROLE test_drop_role");
        assertEquals("TEST_DROP_ROLE successfully dropped.", cell("DROP ROLE IF EXISTS test_drop_role"));
        assertEquals("Drop statement executed successfully (TEST_DROP_ROLE already dropped).",
            cell("DROP ROLE IF EXISTS test_drop_role"));
        assertMissing("DROP ROLE test_drop_role");
    }

    @Test
    public void testMultipleDropIfExistsInSequence() throws SQLException {
        statement.execute("CREATE TABLE t1 (id INTEGER)");
        statement.execute("CREATE TABLE t2 (id INTEGER)");
        statement.execute("CREATE VIEW v1 AS SELECT * FROM t1");

        // The table goes first: a view on it does not hold it.
        assertEquals("T1 successfully dropped.", cell("DROP TABLE IF EXISTS t1"));
        assertEquals("V1 successfully dropped.", cell("DROP VIEW IF EXISTS v1"));
        assertEquals("T2 successfully dropped.", cell("DROP TABLE IF EXISTS t2"));

        assertEquals("Drop statement executed successfully (T1 already dropped).", cell("DROP TABLE IF EXISTS t1"));
        assertEquals("Drop statement executed successfully (V1 already dropped).", cell("DROP VIEW IF EXISTS v1"));
        assertEquals("Drop statement executed successfully (T2 already dropped).", cell("DROP TABLE IF EXISTS t2"));
    }

    @Test
    public void testDropIfExistsWithQualifiedNames() throws SQLException {
        statement.execute("CREATE SCHEMA test_schema");
        statement.execute("CREATE TABLE test_schema.qualified_table (id INTEGER)");
        statement.execute("CREATE TABLE test_schema.kept_table (id INTEGER)");

        assertEquals("QUALIFIED_TABLE successfully dropped.",
            cell("DROP TABLE IF EXISTS test_schema.qualified_table"));
        assertEquals("Drop statement executed successfully (QUALIFIED_TABLE already dropped).",
            cell("DROP TABLE IF EXISTS test_schema.qualified_table"));
        assertEquals("Drop statement executed successfully (NONEXISTENT already dropped).",
            cell("DROP TABLE IF EXISTS test_schema.nonexistent"));
        assertMissing("SELECT * FROM test_schema.qualified_table");
        assertEquals("0", cell("SELECT COUNT(*) FROM test_schema.kept_table"));
    }
}
