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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A cursor whose FOR loop a BREAK left is as the loop that ran to its end leaves it: open and past its last row. A
 * second FOR over it runs no iteration, a FETCH finds no row, and a CLOSE closes it. The class states the engine's
 * own answer and runs on the embedded engine alone.
 */
public class CursorForLoopLeftByBreakTest {

    private static final String DECLARED = """
        DECLARE c CURSOR FOR SELECT a FROM three ORDER BY a; s VARCHAR DEFAULT ''; v INT; \
        """;

    private DatabaseEngine engine;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE test_db");
        engine.execute("USE DATABASE test_db");
        engine.execute("USE SCHEMA public");
        engine.execute("CREATE TABLE three (a INT)");
        engine.execute("INSERT INTO three VALUES (1), (2), (3)");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private String answer(final String block) {
        return String.valueOf(engine.executeQuery("EXECUTE IMMEDIATE $$ " + block + " $$").getRows().get(0)
            .getValue(0));
    }

    @Test
    public void aSecondLoopOverTheCursorRunsNoIteration() {
        assertEquals("1", answer(DECLARED + """
            BEGIN FOR r IN c DO s := s || r.a; BREAK; END FOR; \
            FOR r IN c DO s := s || r.a; END FOR; RETURN s; END;"""));
        assertEquals("12", answer(DECLARED + """
            BEGIN FOR r IN c DO s := s || r.a; IF (r.a = 2) THEN BREAK; END IF; END FOR; \
            FOR r IN c DO s := s || r.a; END FOR; RETURN s; END;"""));
    }

    @Test
    public void aFetchFindsNoRowAndACloseClosesIt() {
        assertEquals("none", answer(DECLARED + """
            BEGIN FOR r IN c DO BREAK; END FOR; FETCH c INTO v; RETURN NVL(v::VARCHAR, 'none'); END;"""));
        assertEquals("123", answer(DECLARED + """
            BEGIN FOR r IN c DO BREAK; END FOR; CLOSE c; OPEN c; \
            FOR r IN c DO s := s || r.a; END FOR; RETURN s; END;"""));
    }
}
