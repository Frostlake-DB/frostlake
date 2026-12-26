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
 * The binds of a block nested in a branch, a loop or a handler's loop: each takes the variable's value where its
 * statement runs - one the block declares, assigns or loops over - as in a block nested directly in another.
 */
public class NestedBlockInBranchBindTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void table() {
        engine.execute("CREATE TABLE log (m VARCHAR)");
    }

    private void assertLogged(final String expected, final String block) {
        engine.execute(block);
        assertAnswer(expected, "SELECT LISTAGG(NVL(m, 'null'), ',') WITHIN GROUP (ORDER BY m) FROM log");
        engine.execute("TRUNCATE TABLE log");
    }

    @Test
    public void aVariableTheBlockAssigns() {
        assertLogged("5", "DECLARE x INT DEFAULT 1; BEGIN IF (TRUE) THEN BEGIN x := 5; INSERT INTO log VALUES (:x); "
            + "END; END IF; END");
        assertLogged("11,6", "DECLARE x INT DEFAULT 1; BEGIN FOR j IN 1 TO 2 DO BEGIN x := x + 5; INSERT INTO log "
            + "VALUES (:x); END; END FOR; END");
        assertLogged("7", "DECLARE x INT DEFAULT 1; BEGIN CASE (1) WHEN 1 THEN BEGIN SELECT 7 INTO :x; INSERT INTO log "
            + "VALUES (:x); END; END CASE; END");
    }

    @Test
    public void aVariableTheBlockDeclares() {
        assertLogged("5", "BEGIN IF (TRUE) THEN BEGIN LET y := 5; INSERT INTO log VALUES (:y); END; END IF; END");
        assertLogged("6", "BEGIN IF (TRUE) THEN DECLARE y INT DEFAULT 6; BEGIN INSERT INTO log VALUES (:y); END; "
            + "END IF; END");
        assertLogged("inner,outer", "DECLARE y VARCHAR DEFAULT 'outer'; BEGIN IF (TRUE) THEN DECLARE y VARCHAR DEFAULT "
            + "'inner'; BEGIN INSERT INTO log VALUES (:y); END; INSERT INTO log VALUES (:y); END IF; END");
    }

    @Test
    public void aLoopsCounter() {
        assertLogged("11,12,21,22", "BEGIN FOR j IN 1 TO 2 DO BEGIN FOR i IN 1 TO 2 DO INSERT INTO log VALUES (:j || "
            + ":i); END FOR; END; END FOR; END");
    }

    @Test
    public void theNamesOfAHandlerAndTheRowCount() {
        assertLogged("100051 Division by zero", "BEGIN IF (TRUE) THEN BEGIN SELECT 1/0; EXCEPTION WHEN OTHER THEN "
            + "INSERT INTO log VALUES (:SQLCODE || ' ' || :SQLERRM); END; END IF; END");
        assertLogged("1,a", "BEGIN IF (TRUE) THEN BEGIN INSERT INTO log VALUES ('a'); INSERT INTO log VALUES "
            + "(:SQLROWCOUNT); END; END IF; END");
    }

    @Test
    public void aNameNoVariableDeclaresIsRefused() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 51 | invalid identifier 'NOPE'",
            "BEGIN IF (TRUE) THEN BEGIN INSERT INTO log VALUES (:nope); END; END IF; END");
    }
}
