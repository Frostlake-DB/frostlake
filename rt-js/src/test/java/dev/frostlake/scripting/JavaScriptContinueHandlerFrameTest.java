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

import org.junit.jupiter.api.Test;

/**
 * A block's CONTINUE handler takes the failure of the JavaScript procedure it calls, and no error of a procedure or a
 * block that one sends: each ends at its error, and the procedure's own {@code try} sees it.
 */
public class JavaScriptContinueHandlerFrameTest extends MeasuredCellsTestSupport {

    @Test
    public void whatAJavaScriptProcedureSendsEndsAtItsError() {
        engine.execute("CREATE TABLE log (m VARCHAR)");
        engine.execute("CREATE TABLE done (n INT)");
        engine.execute("CREATE PROCEDURE failing() RETURNS VARCHAR LANGUAGE SQL AS 'BEGIN FOR i IN 1 TO 3 DO INSERT INTO "
            + "done VALUES (:i); SELECT 1/0; END FOR; RETURN ''finished''; END'");
        engine.execute("CREATE PROCEDURE sending(text VARCHAR) RETURNS VARCHAR LANGUAGE JAVASCRIPT AS "
            + "'snowflake.execute({sqlText: TEXT}); return \"finished\";'");
        engine.execute("CREATE PROCEDURE catching(text VARCHAR) RETURNS VARCHAR LANGUAGE JAVASCRIPT AS "
            + "'try { snowflake.execute({sqlText: TEXT}); } catch (e) { return \"caught\"; } return \"finished\";'");
        final String[] texts = {"CALL failing()", "BEGIN FOR i IN 1 TO 3 DO INSERT INTO done VALUES (1); SELECT 1/0; "
            + "END FOR; END"};
        for (final String text : texts) {
            assertAnswer("went on", "BEGIN CALL sending('" + text + "'); RETURN 'went on'; EXCEPTION WHEN OTHER "
                + "CONTINUE THEN INSERT INTO log VALUES ('caller'); END");
            assertAnswer("1", "SELECT LISTAGG(n, ',') FROM done");
            assertAnswer("caller", "SELECT LISTAGG(m, ',') FROM log");
            assertAnswer("caught", "DECLARE x VARCHAR; BEGIN x := (CALL catching('" + text + "')); RETURN x; EXCEPTION "
                + "WHEN OTHER CONTINUE THEN INSERT INTO log VALUES ('caller'); END");
            assertAnswer("1,1", "SELECT LISTAGG(n, ',') FROM done");
            assertAnswer("caller", "SELECT LISTAGG(m, ',') FROM log");
            engine.execute("TRUNCATE TABLE done");
            engine.execute("TRUNCATE TABLE log");
        }
    }
}
