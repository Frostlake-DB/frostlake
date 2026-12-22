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

package dev.frostlake.examples;

import dev.frostlake.DatabaseEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DROP FUNCTION and DROP PROCEDURE name the routine by its argument types: the signature written must be the one the
 * routine was created with, IF EXISTS makes a second drop a no-op, and a schema-qualified name reaches another schema.
 */
public class DropFunctionProcedureParametersExampleTest {

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE demo_db");
        engine.execute("USE DATABASE demo_db");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** How many user routines of {@code kind} (FUNCTIONS or PROCEDURES) named {@code name} are listed. */
    private int listed(final String kind, final String name, final String schema) {
        return engine.executeQuery("SHOW USER " + kind + " LIKE '" + name + "' IN SCHEMA " + schema).getRowCount();
    }

    /** Creates a routine, checks it is listed, drops it with {@code drop}, and checks it is gone. */
    private void createThenDrop(final String kind, final String name, final String create, final String drop) {
        engine.execute(create);
        assertEquals(1, listed(kind, name, "PUBLIC"), create);
        engine.execute(drop);
        assertEquals(0, listed(kind, name, "PUBLIC"), drop);
    }

    @Test
    public void demonstrateDropWithParameters() {
        createThenDrop("FUNCTIONS", "SIMPLE_FUNC",
            "CREATE FUNCTION simple_func(x INTEGER) RETURNS INTEGER LANGUAGE SQL AS 'x + 1'",
            "DROP FUNCTION simple_func(INTEGER)");
        createThenDrop("FUNCTIONS", "ADD_NUMBERS",
            "CREATE FUNCTION add_numbers(a INTEGER, b INTEGER) RETURNS INTEGER LANGUAGE SQL AS 'a + b'",
            "DROP FUNCTION add_numbers(INTEGER, INTEGER)");
        createThenDrop("FUNCTIONS", "GET_CONSTANT",
            "CREATE FUNCTION get_constant() RETURNS INTEGER LANGUAGE SQL AS '42'",
            "DROP FUNCTION get_constant()");
        createThenDrop("FUNCTIONS", "GREET",
            "CREATE FUNCTION greet(name VARCHAR) RETURNS VARCHAR LANGUAGE SQL AS 'name'",
            "DROP FUNCTION greet(VARCHAR)");
        createThenDrop("FUNCTIONS", "FORMAT_RECORD",
            "CREATE FUNCTION format_record(id INTEGER, name VARCHAR, active INTEGER) RETURNS VARCHAR"
                + " LANGUAGE SQL AS 'name'",
            "DROP FUNCTION format_record(INTEGER, VARCHAR, INTEGER)");
        createThenDrop("PROCEDURES", "SIMPLE_PROC",
            "CREATE PROCEDURE simple_proc(x INTEGER) RETURNS INTEGER LANGUAGE SQL AS 'BEGIN RETURN x + 1; END'",
            "DROP PROCEDURE simple_proc(INTEGER)");
        createThenDrop("PROCEDURES", "CALCULATE",
            "CREATE PROCEDURE calculate(a INTEGER, b INTEGER) RETURNS INTEGER LANGUAGE SQL"
                + " AS 'BEGIN RETURN a * b; END'",
            "DROP PROCEDURE calculate(INTEGER, INTEGER)");
    }

    @Test
    public void ifExistsMakesASecondDropANoOp() {
        createThenDrop("FUNCTIONS", "TEST_FUNC",
            "CREATE FUNCTION test_func(x INTEGER) RETURNS INTEGER LANGUAGE SQL AS 'x * 2'",
            "DROP FUNCTION IF EXISTS test_func(INTEGER)");
        assertEquals("Drop statement executed successfully (TEST_FUNC already dropped).",
            engine.executeQuery("DROP FUNCTION IF EXISTS test_func(INTEGER)").getRows().get(0).getValue(0));
    }

    @Test
    public void aSchemaQualifiedNameReachesItsSchema() {
        engine.execute("CREATE SCHEMA util_schema");
        engine.execute("USE SCHEMA PUBLIC");
        engine.execute("CREATE FUNCTION util_schema.compute(x INTEGER) RETURNS INTEGER LANGUAGE SQL AS 'x * 2'");
        assertEquals(1, listed("FUNCTIONS", "COMPUTE", "util_schema"));
        engine.execute("DROP FUNCTION util_schema.compute(INTEGER)");
        assertEquals(0, listed("FUNCTIONS", "COMPUTE", "util_schema"));
    }

    @Test
    public void aDropNamingOtherArgumentTypesIsRefused() {
        engine.execute("CREATE FUNCTION validate(x INTEGER, y INTEGER) RETURNS INTEGER LANGUAGE SQL AS 'x + y'");
        assertEquals("SQL compilation error:\nFunction 'DEMO_DB.PUBLIC.VALIDATE' does not exist or not authorized."
            + " Your primary role SYSADMIN must have at least one privilege granted on FUNCTION"
            + " DEMO_DB.PUBLIC.VALIDATE.",
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute("DROP FUNCTION validate(VARCHAR, VARCHAR)");
                }
            }).getMessage());
        assertEquals(1, listed("FUNCTIONS", "VALIDATE", "PUBLIC"), "the wrong signature dropped nothing");
        engine.execute("DROP FUNCTION validate(INTEGER, INTEGER)");
        assertEquals(0, listed("FUNCTIONS", "VALIDATE", "PUBLIC"));
    }
}
