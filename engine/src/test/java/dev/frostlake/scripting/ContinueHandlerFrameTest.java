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

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Whose errors a CONTINUE handler takes: those of the statements between the BEGIN and the EXCEPTION of its own
 * block, a loop's in it going on with the loop. A body the block runs - a called procedure's, a dynamic text's - is a
 * frame of its own: an error in it ends it, and the handler takes the CALL's failure, going on after the CALL. An
 * error of the handler's own statements is not its block's to handle: it ends the block, and an enclosing block's
 * handler takes it.
 */
public class ContinueHandlerFrameTest extends MeasuredCellsTestSupport {

    private static final String LOGS = " EXCEPTION WHEN OTHER CONTINUE THEN INSERT INTO log VALUES (:SQLCODE || ' ' "
        + "|| :SQLSTATE || ' ' || :SQLERRM); END";
    private static final String DIVISION = "100051 22012 Uncaught exception of type 'STATEMENT_ERROR' on line 1 at "
        + "position 55 : Division by zero";

    @BeforeEach
    public void procedures() {
        engine.execute("CREATE TABLE log (m VARCHAR)");
        engine.execute("CREATE TABLE done (n INT)");
        engine.execute("CREATE PROCEDURE failing() RETURNS VARCHAR LANGUAGE SQL AS "
            + "'BEGIN FOR i IN 1 TO 3 DO INSERT INTO done VALUES (:i); SELECT 1/0; END FOR; RETURN ''finished''; END'");
    }

    private void assertLogged(final String expected) {
        assertAnswer(expected, "SELECT NVL(LISTAGG(m, '; ') WITHIN GROUP (ORDER BY m), 'nothing') FROM log");
        engine.execute("TRUNCATE TABLE log");
    }

    private void assertDone(final String expected) {
        assertAnswer(expected, "SELECT NVL(LISTAGG(n, ',') WITHIN GROUP (ORDER BY n), 'nothing') FROM done");
        engine.execute("TRUNCATE TABLE done");
    }

    private void assertRefused(final String expected, final String sql) {
        assertEngineAnswer("REFUSED " + expected, sql);
    }

    @Test
    public void aCalledProcedureEndsAtItsError() {
        assertAnswer("went on", "BEGIN CALL failing(); RETURN 'went on';" + LOGS);
        assertLogged(DIVISION);
        assertDone("1");
        assertAnswer("went on null",
            "DECLARE x VARCHAR; BEGIN x := (CALL failing()); RETURN 'went on ' || NVL(x, 'null');" + LOGS);
        assertLogged(DIVISION);
        assertDone("1");
        // The caller's loop goes on after the CALL.
        assertAnswer("went on", "BEGIN FOR j IN 1 TO 2 DO CALL failing(); INSERT INTO done VALUES (9); END FOR; "
            + "RETURN 'went on';" + LOGS);
        assertLogged(DIVISION + "; " + DIVISION);
        assertDone("1,1,9,9");
    }

    @Test
    public void anExitHandlerTakesTheSameFailure() {
        assertAnswer("exit 100051 22012 Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 55 : "
            + "Division by zero", "BEGIN CALL failing(); RETURN 'went on'; EXCEPTION WHEN STATEMENT_ERROR EXIT THEN "
            + "RETURN 'exit ' || SQLCODE || ' ' || SQLSTATE || ' ' || SQLERRM; END");
        assertDone("1");
    }

    @Test
    public void nestedProceduresEndUpToTheHandler() {
        engine.execute("CREATE PROCEDURE middle() RETURNS VARCHAR LANGUAGE SQL AS "
            + "'BEGIN FOR i IN 1 TO 2 DO CALL failing(); INSERT INTO done VALUES (7); END FOR; RETURN 1; END'");
        assertAnswer("went on", "BEGIN CALL middle(); RETURN 'went on';" + LOGS);
        assertLogged("100051 22012 Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 25 : Uncaught "
            + "exception of type 'STATEMENT_ERROR' on line 1 at position 55 : Division by zero");
        assertDone("1");
        // A handler of the procedure between takes it, and its caller sees no failure.
        engine.execute("CREATE PROCEDURE handling() RETURNS VARCHAR LANGUAGE SQL AS $$BEGIN FOR i IN 1 TO 2 DO CALL "
            + "failing(); INSERT INTO done VALUES (7); END FOR; RETURN 'handled'; EXCEPTION WHEN OTHER CONTINUE THEN "
            + "INSERT INTO log VALUES ('middle ' || :SQLCODE); END$$");
        assertAnswer("handled", "DECLARE x VARCHAR; BEGIN x := (CALL handling()); RETURN x;" + LOGS);
        assertLogged("middle 100051; middle 100051");
        assertDone("1,1,7,7");
    }

    @Test
    public void anExceptionTheProcedureRaisesIsTheCallsFailure() {
        engine.execute("CREATE PROCEDURE raising() RETURNS VARCHAR LANGUAGE SQL AS $$DECLARE e1 EXCEPTION (-20001, "
            + "'mine'); BEGIN FOR i IN 1 TO 2 DO INSERT INTO done VALUES (:i); RAISE e1; END FOR; RETURN 1; END$$");
        assertAnswer("went on", "DECLARE e1 EXCEPTION (-20005, 'the caller''s'); BEGIN CALL raising(); RETURN "
            + "'went on'; EXCEPTION WHEN e1 CONTINUE THEN INSERT INTO log VALUES ('e1'); WHEN STATEMENT_ERROR CONTINUE "
            + "THEN INSERT INTO log VALUES (:SQLCODE || ' ' || :SQLSTATE || ' ' || :SQLERRM); END");
        assertLogged("-20001 P0001 Uncaught exception of type 'E1' on line 1 at position 94 : mine");
        assertDone("1");
    }

    @Test
    public void aDynamicBlockEndsAtItsError() {
        final String text = "'BEGIN FOR i IN 1 TO 3 DO INSERT INTO done VALUES (5); SELECT 1/0; END FOR; END'";
        final String failure = "100051 22012 Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 54 : "
            + "Division by zero";
        assertAnswer("went on", "BEGIN EXECUTE IMMEDIATE " + text + "; RETURN 'went on';" + LOGS);
        assertLogged(failure);
        assertDone("5");
        assertAnswer("went on", "DECLARE rs RESULTSET; BEGIN rs := (EXECUTE IMMEDIATE " + text
            + "); RETURN 'went on';" + LOGS);
        assertLogged(failure);
        assertDone("5");
    }

    @Test
    public void aBlockAJavaHandlerSendsEndsAtItsError() {
        engine.execute("CREATE PROCEDURE sending() RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = '11' PACKAGES = "
            + "('com.snowflake:snowpark:latest') HANDLER = 'H.run' AS $$\nimport com.snowflake.snowpark_java.*;\n"
            + "class H {\n  public static String run(Session s) {\n    s.sql(\"CALL failing()\").collect();\n"
            + "    return \"finished\";\n  }\n}\n$$");
        assertAnswer("went on", "BEGIN CALL sending(); RETURN 'went on'; EXCEPTION WHEN OTHER CONTINUE THEN INSERT "
            + "INTO log VALUES (:SQLCODE); END");
        assertDone("1");
        assertAnswer("1", "SELECT COUNT(*) FROM log");
    }

    @Test
    public void aTransactionTheProcedureLeftOpenIsRolledBack() {
        engine.execute("CREATE PROCEDURE opening() RETURNS VARCHAR LANGUAGE SQL AS $$BEGIN BEGIN TRANSACTION; FOR i IN "
            + "1 TO 2 DO INSERT INTO done VALUES (4); SELECT 1/0; END FOR; COMMIT; RETURN 1; END$$");
        assertAnswer("went on", "BEGIN CALL opening(); INSERT INTO done VALUES (6); RETURN 'went on';" + LOGS);
        assertLogged("90232 25000 Stored procedure execution error: Scoped transaction started in stored procedure is "
            + "incomplete and it was rolled back.");
        assertDone("6");
        assertAnswer("null", "SELECT CURRENT_TRANSACTION()");
    }

    @Test
    public void anErrorOfTheHandlersLoopEndsTheBlock() {
        assertRefused("Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 6 : Division by zero",
            "BEGIN SELECT 1/0; RETURN 'x'; EXCEPTION WHEN OTHER CONTINUE THEN FOR i IN 1 TO 1 DO RAISE; END FOR; END");
        assertRefused("Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 113 : Numeric value 'q' is "
            + "not recognized", "BEGIN FOR j IN 1 TO 2 DO SELECT 1/0; END FOR; RETURN 'x'; EXCEPTION WHEN OTHER CONTINUE "
            + "THEN  FOR i IN 1 TO 2 DO SELECT 'q'::INT; END FOR; END");
        assertRefused("Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 65 : Uncaught exception of "
            + "type 'STATEMENT_ERROR' on line 1 at position 55 : Division by zero",
            "BEGIN SELECT 1/0; RETURN 'x'; EXCEPTION WHEN OTHER CONTINUE THEN CALL failing(); END");
        assertDone("1");
    }

    @Test
    public void anEnclosingBlocksHandlerTakesTheErrorOfAHandler() {
        assertAnswer("after", "BEGIN BEGIN SELECT 1/0; EXCEPTION WHEN OTHER CONTINUE THEN FOR i IN 1 TO 3 DO INSERT "
            + "INTO done VALUES (:i); SELECT 'q'::INT; END FOR; END; RETURN 'after';" + LOGS);
        assertLogged("100038 22018 Numeric value 'q' is not recognized");
        assertDone("1");
        // In a loop, the loop goes on after the nested block.
        assertAnswer("after", "BEGIN FOR j IN 1 TO 2 DO BEGIN SELECT 1/0; EXCEPTION WHEN OTHER CONTINUE THEN FOR i IN "
            + "1 TO 3 DO INSERT INTO done VALUES (:j * 10 + :i); RAISE; END FOR; END; INSERT INTO done VALUES (:j); "
            + "END FOR; RETURN 'after';" + LOGS);
        assertLogged("100051 22012 Division by zero; 100051 22012 Division by zero");
        assertDone("1,2,11,21");
    }

    @Test
    public void aBlockInAHandlerHasItsOwnHandlers() {
        assertAnswer("went on", "BEGIN SELECT 1/0; SELECT 1/0; RETURN 'went on'; EXCEPTION WHEN OTHER CONTINUE THEN "
            + "BEGIN FOR i IN 1 TO 2 DO SELECT 'q'::INT; END FOR; EXCEPTION WHEN OTHER CONTINUE THEN INSERT INTO log "
            + "VALUES ('own ' || :SQLERRM); END; INSERT INTO log VALUES ('then ' || :SQLERRM); END");
        assertLogged("own Numeric value 'q' is not recognized; own Numeric value 'q' is not recognized; own Numeric "
            + "value 'q' is not recognized; own Numeric value 'q' is not recognized; then Division by zero; then "
            + "Division by zero");
    }

    /** A nested block that has no handlers leaves its loop's errors to the enclosing block's, and the loop goes on. */
    @Test
    public void theLoopOfANestedBlockWithoutHandlersGoesOn() {
        assertAnswer("n=3", anonymous("DECLARE n INT DEFAULT 0; BEGIN BEGIN FOR i IN 1 TO 3 DO n := n + 1; SELECT 1/0; END "
            + "FOR; END; RETURN 'n=' || n; EXCEPTION WHEN OTHER CONTINUE THEN NULL; END"));
    }

    /** The failure let out is the handler's own statement, not the one the handler took. */
    @Test
    public void aFailingHandlerIsNamedAtItsStatement() {
        assertAnswer("REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 1 at position 115 : Division by zero",
            anonymous("DECLARE n INT DEFAULT 0; BEGIN SELECT 1/0; RETURN 'after n=' || n; EXCEPTION WHEN OTHER CONTINUE "
                + "THEN n := n + 1; SELECT 1/0; END"));
    }

    private static String anonymous(final String body) {
        return "WITH p AS PROCEDURE () RETURNS VARCHAR LANGUAGE SQL AS $$ " + body + " $$ CALL p()";
    }
}
