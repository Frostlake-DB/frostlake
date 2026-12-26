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

package dev.frostlake.functions;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A procedure a statement reads through TO_QUERY's CALL runs once for each FROM item that holds it, wherever the
 * item stands and however often the engine reads it: beside the rows an UPDATE or a DELETE changes, in a subquery of a
 * condition or a value, in a block. What it writes is there once.
 */
public class ToQueryCallRunsOnceTest extends MeasuredCellsTestSupport {

    private static final String CALLED = "TABLE(TO_QUERY('CALL counted()'))";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE d (a INT)");
        engine.execute("CREATE TABLE calls (n INT)");
        engine.execute("CREATE TABLE other (k INT)");
        engine.execute("INSERT INTO other VALUES (1), (2)");
        engine.execute("CREATE PROCEDURE counted() RETURNS TABLE (a INT) LANGUAGE SQL AS $$ DECLARE r RESULTSET; "
            + "BEGIN INSERT INTO calls VALUES (1); r := (SELECT 7 AS a); RETURN TABLE(r); END $$");
        engine.execute("CREATE PROCEDURE seven() RETURNS INT LANGUAGE SQL AS "
            + "'BEGIN INSERT INTO calls VALUES (1); RETURN 7; END'");
    }

    /** Runs a statement over d holding 1 and 7: d's rows afterwards, and how often the procedure ran. */
    private void assertCalls(final String rows, final int calls, final String statement) {
        engine.execute("DELETE FROM d");
        engine.execute("DELETE FROM calls");
        engine.execute("INSERT INTO d VALUES (1), (7)");
        final String sql = statement.replace("<called>", CALLED);
        engine.execute(sql);
        assertEngineAnswer(rows + "|" + calls, "SELECT (SELECT LISTAGG(a, ',') WITHIN GROUP (ORDER BY a) FROM d), "
            + "(SELECT COUNT(*) FROM calls)");
    }

    /** The same, sent on its own and as a block's statement, in the block itself and in a loop of it. */
    private void assertCallsEverywhere(final String rows, final int calls, final String statement) {
        assertCalls(rows, calls, statement);
        assertCalls(rows, calls, "BEGIN " + statement + "; END");
        assertCalls(rows, calls, "BEGIN FOR i IN 1 TO 1 DO " + statement + "; END FOR; END");
    }

    @Test
    public void besideTheRowsAStatementChanges() {
        assertCallsEverywhere("7,7", 1, "UPDATE d SET a = s.a FROM (SELECT a FROM <called>) s WHERE d.a = 1");
        assertCallsEverywhere("7,7", 1, "UPDATE d SET a = s.a FROM <called> s WHERE d.a = 1");
        assertCallsEverywhere("7,7", 1, "UPDATE d SET a = s.a FROM other o, (SELECT * FROM <called>) s WHERE d.a = o.k");
        assertCallsEverywhere("7,7", 1, "UPDATE d SET a = s.a FROM (WITH c AS (SELECT * FROM <called>) SELECT * FROM c) s "
            + "WHERE d.a = 1");
        assertCallsEverywhere("1", 1, "DELETE FROM d USING (SELECT a FROM <called>) s WHERE d.a = s.a");
        assertCallsEverywhere("1", 1, "DELETE FROM d USING <called> s WHERE d.a = s.a");
        assertCallsEverywhere("2,2", 1, "MERGE INTO d USING (SELECT a FROM <called>) s ON d.a <= s.a WHEN MATCHED THEN "
            + "UPDATE SET a = 2");
    }

    @Test
    public void inASubquery() {
        assertCallsEverywhere("1,8", 1, "UPDATE d SET a = 8 WHERE a IN (SELECT a FROM <called>)");
        assertCallsEverywhere("8,8", 1, "UPDATE d SET a = 8 WHERE EXISTS (SELECT a FROM <called>)");
        assertCallsEverywhere("7,7", 1, "UPDATE d SET a = (SELECT MAX(a) FROM <called>)");
        assertCallsEverywhere("1", 1, "DELETE FROM d WHERE a IN (SELECT a FROM <called>)");
        assertCallsEverywhere("1,7,7", 1, "INSERT INTO d SELECT (SELECT MAX(a) FROM <called>)");
        assertCallsEverywhere("1,7,7", 1, "INSERT INTO d VALUES ((SELECT MAX(a) FROM <called>))");
        assertCallsEverywhere("1,7", 1, "SELECT (SELECT MAX(a) FROM <called>)");
        assertCallsEverywhere("1,7", 1, "CREATE OR REPLACE TABLE made AS SELECT (SELECT MAX(a) FROM <called>) AS m");
        assertCalls("1,7,7", 1, "DECLARE x INT DEFAULT (SELECT MAX(a) FROM <called>); BEGIN INSERT INTO d VALUES (:x); "
            + "END");
        assertCalls("1,7,7", 1, "BEGIN IF ((SELECT MAX(a) FROM <called>) = 7) THEN INSERT INTO d VALUES (7); END IF; END");
        assertCalls("1,7,7", 1, "DECLARE x INT; BEGIN x := (SELECT MAX(a) FROM <called>); INSERT INTO d VALUES (:x); "
            + "END");
    }

    @Test
    public void anInsertOfABlock() {
        assertCallsEverywhere("1,7,7", 1, "INSERT INTO d SELECT a FROM <called>");
        assertCallsEverywhere("1,1,7", 1, "INSERT INTO d SELECT 1 FROM TABLE(TO_QUERY('CALL seven()'))");
        assertCalls("1,1,7", 1, "DECLARE q VARCHAR DEFAULT 'CALL seven()'; BEGIN INSERT INTO d SELECT 1 FROM "
            + "TABLE(TO_QUERY(:q)); END");
    }

    @Test
    public void eachItemEachRunAndEachStatementCallsAnew() {
        assertCallsEverywhere("7,7", 2, "UPDATE d SET a = s.a FROM (SELECT x.a FROM <called> x JOIN <called> y ON x.a = "
            + "y.a) s WHERE d.a = 1");
        assertCalls("1,7,7,7", 2, "BEGIN FOR i IN 1 TO 2 DO INSERT INTO d SELECT a FROM <called>; END FOR; END");
        assertCalls("1,7,14", 2, "DECLARE x INT DEFAULT 0; BEGIN FOR i IN 1 TO 2 DO x := x + (SELECT MAX(a) FROM "
            + "<called>); END FOR; INSERT INTO d VALUES (:x); END");
        assertCalls("1,7,21", 3, "DECLARE x INT DEFAULT 0; BEGIN WHILE ((SELECT COUNT(*) FROM calls WHERE n = (SELECT "
            + "MIN(a) - 6 FROM <called>)) < 3) DO x := x + 7; END WHILE; INSERT INTO d VALUES (:x + 7); END");
        engine.execute("CREATE PROCEDURE twice() RETURNS INT LANGUAGE SQL AS $$ BEGIN FOR i IN 1 TO 2 DO INSERT INTO d "
            + "SELECT a FROM TABLE(TO_QUERY('CALL counted()')); END FOR; RETURN 3; END $$");
        assertCalls("1,3,7,7,7", 2, "INSERT INTO d SELECT 3 FROM TABLE(TO_QUERY('CALL twice()'))");
    }

    /** What the procedure reads and writes is whole, though its call is first made for a subquery's columns. */
    @Test
    public void theProceduresOwnStatementsRunInFull() {
        engine.execute("CREATE PROCEDURE copying() RETURNS TABLE (a INT) LANGUAGE SQL AS $$ DECLARE r RESULTSET; BEGIN "
            + "INSERT INTO calls SELECT k FROM other; r := (SELECT SUM(n) + 4 AS a FROM calls); RETURN TABLE(r); END $$");
        for (final String statement : new String[] {
            "UPDATE d SET a = 8 WHERE a IN (SELECT a FROM TABLE(TO_QUERY('CALL copying()')))",
            "UPDATE d SET a = 8 WHERE a = (SELECT MAX(a) FROM TABLE(TO_QUERY('CALL copying()')))",
            "UPDATE d SET a = 8 FROM (SELECT a FROM TABLE(TO_QUERY('CALL copying()'))) s WHERE d.a = s.a"}) {
            assertCallsEverywhere("1,8", 2, statement);
        }
    }

    @Test
    public void aRefusedCallIsMadeOnce() {
        engine.execute("INSERT INTO d VALUES (1)");
        engine.execute("CREATE SEQUENCE drawn");
        engine.execute("CREATE PROCEDURE refused() RETURNS INT LANGUAGE SQL AS "
            + "'BEGIN LET n INT := (SELECT drawn.NEXTVAL); SELECT 1/0; RETURN 1; END'");
        assertRefusedHolding("Division by zero",
            "UPDATE d SET a = 8 WHERE a IN (SELECT 1 FROM TABLE(TO_QUERY('CALL refused()')))");
        assertEngineAnswer("2", "SELECT drawn.NEXTVAL");
    }
}
