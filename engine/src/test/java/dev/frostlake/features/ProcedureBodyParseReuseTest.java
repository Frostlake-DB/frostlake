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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A procedure called again answers as it did the first time it was called: with other arguments, from inside
 * itself, after its body was replaced, and where its body fails.
 */
public class ProcedureBodyParseReuseTest extends BaseDatabaseTest {

    private String called(final String call) {
        return String.valueOf(engine.executeQuery(call).getRows().get(0).getValue(0));
    }

    @Test
    public void eachCallReadsItsOwnArguments() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE twice(n INT) RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
              r INT;
            BEGIN
              SELECT :n * 2 INTO :r;
              RETURN r;
            END
            $$""");
        assertEquals("2", called("CALL twice(1)"));
        assertEquals("14", called("CALL twice(7)"));
        assertEquals("2", called("CALL twice(1)"));
    }

    @Test
    public void aProcedureThatCallsItselfKeepsEachCallsNumbers() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE fact(n INT) RETURNS INT LANGUAGE SQL AS
            $$
            DECLARE
              below INT;
            BEGIN
              IF (n <= 1) THEN
                RETURN 1;
              END IF;
              CALL fact(:n - 1) INTO :below;
              RETURN n * below;
            END
            $$""");
        assertEquals("120", called("CALL fact(5)"));
        assertEquals("6", called("CALL fact(3)"));
        assertEquals("120", called("CALL fact(5)"));
    }

    @Test
    public void aReplacedBodyIsTheOneThatRuns() {
        engine.execute("CREATE OR REPLACE PROCEDURE word() RETURNS VARCHAR LANGUAGE SQL AS 'BEGIN RETURN ''one''; END'");
        assertEquals("one", called("CALL word()"));
        engine.execute("CREATE OR REPLACE PROCEDURE word() RETURNS VARCHAR LANGUAGE SQL AS 'BEGIN RETURN ''two''; END'");
        assertEquals("two", called("CALL word()"));
        assertEquals("two", called("CALL word()"));
    }

    @Test
    public void twoProceduresOfOneBodyRunInTheirOwnSchemas() {
        engine.execute("CREATE TABLE home_rows (v VARCHAR)");
        engine.execute("CREATE SCHEMA other_home");
        engine.execute("USE SCHEMA test_schema");
        engine.execute("CREATE TABLE other_home.home_rows (v VARCHAR)");
        engine.execute("INSERT INTO home_rows VALUES ('here')");
        engine.execute("INSERT INTO other_home.home_rows VALUES ('there')");
        final String body = "'DECLARE r VARCHAR; BEGIN SELECT v INTO :r FROM home_rows; RETURN r; END'";
        engine.execute("CREATE PROCEDURE readhome() RETURNS VARCHAR LANGUAGE SQL AS " + body);
        engine.execute("CREATE PROCEDURE other_home.readhome() RETURNS VARCHAR LANGUAGE SQL AS " + body);
        assertEquals("here", called("CALL readhome()"));
        assertEquals("there", called("CALL other_home.readhome()"));
        assertEquals("here", called("CALL readhome()"));
    }

    @Test
    public void aBodyThatFailsFailsTheSameEachCall() {
        engine.execute("CREATE OR REPLACE PROCEDURE fails() RETURNS INT LANGUAGE SQL AS"
            + " 'BEGIN SELECT 1 FROM no_such_table_here; RETURN 1; END'");
        final Executable call = new Executable() {
            @Override
            public void execute() {
                engine.execute("CALL fails()");
            }
        };
        final String first = assertThrows(RuntimeException.class, call).getMessage();
        final String second = assertThrows(RuntimeException.class, call).getMessage();
        assertTrue(first.contains("NO_SUCH_TABLE_HERE"), first);
        assertEquals(first, second);
    }
}
