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
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A text or a binary declared with no width where no plan sizes it. A call of a handler function or a Snowflake
 * Scripting function declared RETURNS VARCHAR is a VARCHAR no plan sizes: SYSTEM$TYPEOF says VARCHAR, an
 * argument-type sentence VARCHAR(134217728), and a table built over it stores VARCHAR(16777216); one declared
 * RETURNS VARCHAR(16777216) keeps that width, and a SQL expression function is typed by its body. A bare RETURNS
 * BINARY is BINARY and BINARY(67108864) so. A table function's VARCHAR column and FLATTEN's KEY are named
 * VARCHAR(134217728) in an argument-type sentence too, and a scripting variable declared VARCHAR, STRING or TEXT
 * with no width is VARCHAR(134217728) in the declared-return sentence (all live-verified).
 */
public class RoutineUnsizedTextReturnTypeTest extends BaseDatabaseTest {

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

    private static String toJsonRefusal(final String type) {
        return "SQL compilation error: error line 1 at position 7\nInvalid argument types for function 'TO_JSON': ("
            + type + ")";
    }

    private static String declaredReturnRefusal(final int position, final String type) {
        return "SQL compilation error: error line 1 at position " + position
            + "\n Declared return type 'OBJECT' is incompatible with actual return type '" + type + "'";
    }

    @Test
    public void handlerFunctionReturningVarchar() {
        engine.execute("""
            CREATE OR REPLACE FUNCTION rut_j() RETURNS VARCHAR LANGUAGE JAVA HANDLER='H.f' \
            AS 'class H { public static String f() { return "x"; } }'""");
        engine.execute("""
            CREATE OR REPLACE FUNCTION rut_j16() RETURNS VARCHAR(16777216) LANGUAGE JAVA HANDLER='H.f' \
            AS 'class H { public static String f() { return "x"; } }'""");
        engine.execute("""
            CREATE OR REPLACE FUNCTION rut_j5() RETURNS VARCHAR(5) LANGUAGE JAVA HANDLER='H.f' \
            AS 'class H { public static String f() { return "x"; } }'""");
        assertEquals(toJsonRefusal("VARCHAR(134217728)"), refusal("SELECT TO_JSON(rut_j())"));
        assertEquals(toJsonRefusal("VARCHAR(134217728)"), refusal("SELECT TO_JSON(rut_j() || 'a')"));
        assertEquals(toJsonRefusal("VARCHAR(134217728)"), refusal("SELECT TO_JSON(x) FROM (SELECT rut_j() x)"));
        assertEquals(toJsonRefusal("VARCHAR(5)"), refusal("SELECT TO_JSON(rut_j5())"));
        assertEquals("VARCHAR[LOB]", answer("SELECT SYSTEM$TYPEOF(rut_j())"));
        assertEquals("VARCHAR(16777216)[LOB]", answer("SELECT SYSTEM$TYPEOF(rut_j16())"));
        engine.execute("CREATE OR REPLACE TABLE rut_t AS SELECT rut_j() c");
        assertEquals("TEXT 16777216", answer("""
            SELECT data_type || ' ' || character_maximum_length FROM information_schema.columns \
            WHERE table_name = 'RUT_T'"""));
    }

    @Test
    public void handlerFunctionReturningBinary() {
        engine.execute("""
            CREATE OR REPLACE FUNCTION rut_jb() RETURNS BINARY LANGUAGE JAVA HANDLER='H.f' \
            AS 'class H { public static byte[] f() { return new byte[]{1}; } }'""");
        assertEquals(toJsonRefusal("BINARY(67108864)"), refusal("SELECT TO_JSON(rut_jb())"));
        assertEquals("BINARY[LOB]", answer("SELECT SYSTEM$TYPEOF(rut_jb())"));
    }

    @Test
    public void sqlFunctionsReturningVarchar() {
        engine.execute("""
            CREATE OR REPLACE FUNCTION rut_sb() RETURNS VARCHAR LANGUAGE SQL AS $$ BEGIN RETURN 'x'; END $$""");
        engine.execute("CREATE OR REPLACE FUNCTION rut_se() RETURNS VARCHAR AS $$ 'x' $$");
        engine.execute("CREATE OR REPLACE FUNCTION rut_tf() RETURNS TABLE(c VARCHAR) AS $$ SELECT 'x' $$");
        assertEquals(toJsonRefusal("VARCHAR(134217728)"), refusal("SELECT TO_JSON(rut_sb())"));
        assertEquals("VARCHAR[LOB]", answer("SELECT SYSTEM$TYPEOF(rut_sb())"));
        assertEquals("VARCHAR(134217728)[LOB]", answer("SELECT SYSTEM$TYPEOF(IFF(TRUE, 'ab', rut_sb()))"));
        assertEquals("VARCHAR[LOB]", answer("SELECT SYSTEM$TYPEOF(IFF(TRUE, rut_sb(), 'ab'))"));
        assertEquals(toJsonRefusal("VARCHAR(1)"), refusal("SELECT TO_JSON(rut_se())"));
        assertEquals(toJsonRefusal("VARCHAR(134217728)"), refusal("SELECT TO_JSON(c) FROM TABLE(rut_tf())"));
        assertEquals("VARCHAR[LOB]", answer("SELECT SYSTEM$TYPEOF(c) FROM TABLE(rut_tf())"));
    }

    @Test
    public void flattenKeyInAnArgumentTypeSentence() {
        assertEquals(toJsonRefusal("VARCHAR(134217728)"),
            refusal("SELECT TO_JSON(f.key) FROM TABLE(FLATTEN(PARSE_JSON('{\"a\":1}'))) f"));
        assertEquals("VARCHAR[LOB]",
            answer("SELECT SYSTEM$TYPEOF(f.key) FROM TABLE(FLATTEN(PARSE_JSON('{\"a\":1}'))) f"));
    }

    @Test
    public void unsizedScriptingTextVariable() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE rut_pd() RETURNS OBJECT LANGUAGE SQL AS $$ DECLARE v VARCHAR DEFAULT 'x'; \
            BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE rut_pl() RETURNS OBJECT LANGUAGE SQL AS $$ BEGIN LET v VARCHAR := 'x'; \
            RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE rut_ps() RETURNS OBJECT LANGUAGE SQL AS $$ DECLARE v STRING DEFAULT 'x'; \
            BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE rut_p5() RETURNS OBJECT LANGUAGE SQL AS $$ DECLARE v VARCHAR(5) DEFAULT 'x'; \
            BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE rut_p16() RETURNS OBJECT LANGUAGE SQL AS $$ DECLARE v VARCHAR(16777216) \
            DEFAULT 'x'; BEGIN RETURN v; END $$""");
        engine.execute("""
            CREATE OR REPLACE PROCEDURE rut_pc() RETURNS OBJECT LANGUAGE SQL AS $$ DECLARE v CHAR DEFAULT 'x'; \
            BEGIN RETURN v; END $$""");
        assertEquals(declaredReturnRefusal(38, "VARCHAR(134217728)"), refusal("CALL rut_pd()"));
        assertEquals(declaredReturnRefusal(29, "VARCHAR(134217728)"), refusal("CALL rut_pl()"));
        assertEquals(declaredReturnRefusal(37, "VARCHAR(134217728)"), refusal("CALL rut_ps()"));
        assertEquals(declaredReturnRefusal(41, "VARCHAR(5)"), refusal("CALL rut_p5()"));
        assertEquals(declaredReturnRefusal(48, "VARCHAR(16777216)"), refusal("CALL rut_p16()"));
        assertEquals(declaredReturnRefusal(35, "VARCHAR(1)"), refusal("CALL rut_pc()"));
    }
}
