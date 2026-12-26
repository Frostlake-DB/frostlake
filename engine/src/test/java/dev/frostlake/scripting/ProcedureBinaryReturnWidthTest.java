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

package dev.frostlake.scripting;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A BINARY returned or assigned under a declared width. A SQL procedure's text answer of a BINARY is its hex
 * whatever width RETURNS VARCHAR(n) declares - a variable, a parameter, a LET and a cast alike - where a SQL
 * function with the same body is refused as too long, and every other source type is held to the procedure's
 * width. A BINARY(n) of fewer bytes than the value refuses it, returned from a procedure or a function and
 * assigned to a variable alike, 100145 / 22000, while a text read into the BINARY(n) is not held to it
 * (live-verified).
 */
public class ProcedureBinaryReturnWidthTest extends BaseDatabaseTest {

    private Object answer(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final Object value = rs.getRows().get(0).getValue(0);
        return value == null ? null : value.toString();
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }).getMessage();
    }

    private static String tooLong(final int position, final String sentence) {
        return "Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position " + position + " : " + sentence;
    }

    @Test
    public void procedureTextAnswerOfBinaryIgnoresTheWidth() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_var() RETURNS VARCHAR(2) LANGUAGE SQL AS $$ DECLARE v BINARY DEFAULT \
            TO_BINARY('414243'); BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_par(p BINARY) RETURNS VARCHAR(2) LANGUAGE SQL AS $$ BEGIN RETURN p; \
            END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_let() RETURNS VARCHAR(2) LANGUAGE SQL AS $$ BEGIN LET v BINARY := \
            TO_BINARY('414243'); RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_cast() RETURNS VARCHAR(2) LANGUAGE SQL AS $$ BEGIN RETURN \
            TO_BINARY('414243')::BINARY; END $$""");
        assertEquals("414243", answer("CALL pbw_var()"));
        assertEquals("414243", answer("CALL pbw_par(TO_BINARY('414243'))"));
        assertEquals("414243", answer("CALL pbw_let()"));
        assertEquals("414243", answer("CALL pbw_cast()"));
    }

    @Test
    public void otherSourcesAndFunctionsKeepTheWidth() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_tm() RETURNS VARCHAR(5) LANGUAGE SQL AS $$ DECLARE v TIME DEFAULT \
            '12:34:56'::TIME; BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_vc() RETURNS VARCHAR(5) LANGUAGE SQL AS $$ DECLARE v VARCHAR DEFAULT \
            'abcdefgh'; BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE FUNCTION fbw_var() RETURNS VARCHAR(5) LANGUAGE SQL AS $$ DECLARE v BINARY DEFAULT \
            TO_BINARY('414243'); BEGIN RETURN v; END $$""");
        assertEquals(tooLong(55, "String '12:34:56' is too long and would be truncated"), refusal("CALL pbw_tm()"));
        assertEquals(tooLong(52, "String 'abcdefgh' is too long and would be truncated"), refusal("CALL pbw_vc()"));
        assertEquals(tooLong(60, "String '414243' is too long and would be truncated"), refusal("SELECT fbw_var()"));
    }

    @Test
    public void binaryWidthRefusesALongerBinary() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_b2() RETURNS BINARY(2) LANGUAGE SQL AS $$ DECLARE v BINARY DEFAULT \
            TO_BINARY('414243'); BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_b2lit() RETURNS BINARY(2) LANGUAGE SQL AS $$ BEGIN RETURN X'414243'; \
            END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_b5() RETURNS BINARY(5) LANGUAGE SQL AS $$ DECLARE v BINARY DEFAULT \
            TO_BINARY('414243'); BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pbw_b2txt() RETURNS BINARY(2) LANGUAGE SQL AS $$ DECLARE v VARCHAR DEFAULT \
            '414243'; BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE FUNCTION fbw_b2() RETURNS BINARY(2) LANGUAGE SQL AS $$ DECLARE v BINARY DEFAULT \
            TO_BINARY('414243'); BEGIN RETURN v; END $$""");
        final String binaryTooLong = "Binary value '414243' is too long and would be truncated";
        assertEquals(tooLong(60, binaryTooLong), refusal("CALL pbw_b2()"));
        assertEquals(tooLong(14, binaryTooLong), refusal("CALL pbw_b2lit()"));
        assertEquals(tooLong(60, binaryTooLong), refusal("SELECT fbw_b2()"));
        assertEquals("414243", answer("CALL pbw_b5()"));
        assertEquals("414243", answer("CALL pbw_b2txt()"));
    }

    @Test
    public void binaryVariableIsHeldToItsWidth() {
        assertEquals("100145 22000 Binary value '414243' is too long and would be truncated", answer("""
            EXECUTE IMMEDIATE $$ BEGIN LET v BINARY(2) := TO_BINARY('414243'); RETURN v; EXCEPTION WHEN OTHER THEN \
            RETURN SQLCODE || ' ' || SQLSTATE || ' ' || SQLERRM; END $$"""));
        assertEquals("100145 22000 Binary value '414243' is too long and would be truncated", answer("""
            EXECUTE IMMEDIATE $$ DECLARE v BINARY(2); BEGIN v := X'414243'; RETURN v; EXCEPTION WHEN OTHER THEN \
            RETURN SQLCODE || ' ' || SQLSTATE || ' ' || SQLERRM; END $$"""));
        assertEquals("414243", answer("""
            EXECUTE IMMEDIATE $$ BEGIN LET v BINARY(2) := '414243'; RETURN v; EXCEPTION WHEN OTHER THEN \
            RETURN SQLCODE || ' ' || SQLSTATE || ' ' || SQLERRM; END $$"""));
        assertEquals("414243",
            answer("EXECUTE IMMEDIATE $$ DECLARE v BINARY(3); BEGIN v := X'414243'; RETURN v; END $$"));
    }
}
