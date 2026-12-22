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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A routine called in a VALUES row takes the arguments it takes in a SELECT list, and refuses the others there too. */
public class RoutineArgumentsInValuesTest extends BaseDatabaseTest {

    @BeforeEach
    public void routines() {
        engine.execute("CREATE TABLE vt (a INT, b VARCHAR)");
        engine.execute("CREATE FUNCTION oi(a DATE) RETURNS INT AS '1'");
        engine.execute("CREATE FUNCTION oi(a ARRAY) RETURNS INT AS '2'");
        engine.execute("CREATE FUNCTION o1(a DATE) RETURNS INT AS '1'");
        engine.execute("CREATE FUNCTION ob(a BOOLEAN) RETURNS INT AS '3'");
        engine.execute("CREATE FUNCTION ob(a ARRAY) RETURNS INT AS '4'");
    }

    private void assertNoSignature(final String sql, final int position, final String function, final String types) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }, sql);
        assertEquals("SQL compilation error: error line 1 at position " + position
            + "\nInvalid argument types for function '" + function + "': (" + types + ")", refused.getMessage(), sql);
    }

    private long rows() {
        return ((Number) engine.executeQuery("SELECT COUNT(*) FROM vt").getRows().get(0).getValue(0)).longValue();
    }

    private List<Object> firstRow(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValues();
    }

    @Test
    public void aSelectRefusesAnArgumentNoOverloadTakes() {
        assertNoSignature("SELECT oi(TRUE)", 7, "OI", "BOOLEAN");
        assertNoSignature("SELECT o1(TRUE)", 7, "O1", "BOOLEAN");
    }

    @Test
    public void anInsertedRowRefusesIt() {
        assertNoSignature("INSERT INTO vt VALUES (oi(TRUE), 'x')", 23, "OI", "BOOLEAN");
        assertNoSignature("INSERT INTO vt VALUES (o1(TRUE), 'x')", 23, "O1", "BOOLEAN");
        assertNoSignature("INSERT INTO vt VALUES (oi(5), 'x')", 23, "OI", "NUMBER(1,0)");
        assertNoSignature("INSERT INTO vt VALUES (ob(TRUE), 'x'), (oi(TRUE), 'y')", 40, "OI", "BOOLEAN");
        assertEquals(0L, rows());
    }

    @Test
    public void aValuesRelationRefusesIt() {
        assertNoSignature("SELECT * FROM VALUES (oi(TRUE))", 22, "OI", "BOOLEAN");
        assertNoSignature("SELECT * FROM (VALUES (oi(TRUE)))", 23, "OI", "BOOLEAN");
        assertNoSignature("SELECT * FROM VALUES (1 + oi(TRUE))", 26, "OI", "BOOLEAN");
        assertNoSignature("SELECT * FROM VALUES (ob(TO_DATE('2024-01-01')))", 22, "OB", "DATE");
    }

    @Test
    public void aMultiTableInsertRefusesIt() {
        assertNoSignature("INSERT ALL INTO vt (a) VALUES (oi(TRUE)) SELECT 1", 31, "OI", "BOOLEAN");
        assertEquals(0L, rows());
    }

    @Test
    public void theOverloadASelectChoosesIsTheOneAValuesRowRuns() {
        assertEquals(firstRow("SELECT oi('2024-01-01'), oi(NULL), ob(1), ob('true'), ob(TRUE)"),
            firstRow("SELECT * FROM VALUES (oi('2024-01-01'), oi(NULL), ob(1), ob('true'), ob(TRUE))"));
        assertEquals("[1, 2, 3, 3, 3]",
            firstRow("SELECT * FROM VALUES (oi('2024-01-01'), oi(NULL), ob(1), ob('true'), ob(TRUE))").toString());
        engine.execute("INSERT INTO vt VALUES (ob(TRUE), 'x'), (oi('2024-01-01'), 'y')");
        engine.execute("INSERT ALL INTO vt (a, b) VALUES (ob(k), 'z') SELECT TRUE k");
        assertEquals("1y,3x,3z",
            firstRow("SELECT LISTAGG(a || b, ',') WITHIN GROUP (ORDER BY a, b) FROM vt").get(0));
    }
}
