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

package dev.frostlake.features;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ProcedureDefaultParamsTest extends BaseDatabaseTest {

    /** The first cell a statement answers, as text. */
    private String answerOf(final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
    }

    @Test
    public void testProcedureDefaultIntegerParam() {
        engine.execute(
            "CREATE OR REPLACE PROCEDURE add_rows(n INTEGER DEFAULT 7) " +
            "RETURNS INTEGER " +
            "LANGUAGE SQL " +
            "AS $$ BEGIN RETURN n + 1; END $$"
        );
        assertEquals("8", answerOf("CALL add_rows()"));
        assertEquals("3", answerOf("CALL add_rows(2)"));
    }

    @Test
    public void testProcedureDefaultStringParam() {
        engine.execute(
            "CREATE OR REPLACE PROCEDURE greet(name VARCHAR DEFAULT 'World') " +
            "RETURNS VARCHAR " +
            "LANGUAGE SQL " +
            "AS $$ BEGIN RETURN 'hello ' || name; END $$"
        );
        assertEquals("hello World", answerOf("CALL greet()"));
        assertEquals("hello Alice", answerOf("CALL greet('Alice')"));
    }

    @Test
    public void testMixedDefaultAndRequired() {
        engine.execute(
            "CREATE OR REPLACE PROCEDURE compute(x INTEGER, y INTEGER DEFAULT 10) " +
            "RETURNS INTEGER " +
            "LANGUAGE SQL " +
            "AS $$ BEGIN RETURN x * 100 + y; END $$"
        );
        // x is required, y has default
        assertEquals("510", answerOf("CALL compute(5)"));
        assertEquals("520", answerOf("CALL compute(5, 20)"));
    }

    @Test
    public void testMissingRequiredParamThrows() {
        engine.execute(
            "CREATE OR REPLACE PROCEDURE strict_proc(x INTEGER) " +
            "RETURNS INTEGER " +
            "LANGUAGE SQL " +
            "AS $$ BEGIN RETURN x; END $$"
        );
        assertEquals("SQL compilation error: error line 0 at position -1\nInvalid argument types for function 'STRICT_PROC': ()", assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                engine.execute("CALL strict_proc()");
            }
        }).getMessage());
    }

    @Test
    public void testDefaultParamVisibleInShowProcedures() {
        engine.execute(
            "CREATE OR REPLACE PROCEDURE with_default(i INTEGER DEFAULT 0) " +
            "RETURNS INTEGER " +
            "LANGUAGE SQL " +
            "AS $$ BEGIN RETURN i; END $$"
        );
        final ResultSet rs = engine.executeQuery("SHOW PROCEDURES");
        assertNotNull(rs);
        boolean found = false;
        for (int i = 0; i < rs.getRowCount(); i++) {
            if ("WITH_DEFAULT".equalsIgnoreCase(rs.getRows().get(i).getValue(1).toString())) {
                found = true;
                final String sig = rs.getRows().get(i).getValue(rs.getColumnIndex("arguments")).toString();
                assertTrue(sig.contains("WITH_DEFAULT"), "Signature should contain procedure name");
            }
        }
        assertTrue(found);
    }
}
