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

package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * A GENERATOR's bound read from a table of one row is echoed by the plan as the row's value, but a value drawn anew
 * for each row is none of the row's: the echo keeps the call and the read of the table, so the refusal is the same on
 * every run.
 */
public class GeneratorBoundDrawnValueTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE gt (a INT)");
        engine.execute("INSERT INTO gt VALUES (1)");
    }

    @Test
    public void aDrawnValueIsEchoedAsItsCall() {
        assertCells(new String[][] {
            {"SELECT 1 FROM TABLE(GENERATOR(ROWCOUNT => (SELECT RANDOM() FROM gt)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be constant, found "
                + "'(SELECT RANDOM() AS \"RANDOM()\" FROM GT AS GT)'"},
            {"SELECT 1 FROM TABLE(GENERATOR(ROWCOUNT => (SELECT UNIFORM(1, 5, RANDOM()) AS r FROM gt)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be "
                + "constant, found '(SELECT UNIFORM(1, 5, RANDOM()) AS \"R\" FROM GT AS GT)'", ENGINE_ONLY},
            {"SELECT 1 FROM TABLE(GENERATOR(ROWCOUNT => (SELECT UUID_STRING() FROM gt)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be "
                + "constant, found '(SELECT UUID_STRING() AS \"UUID_STRING()\" FROM GT AS GT)'", ENGINE_ONLY},
            {"SELECT 1 FROM TABLE(GENERATOR(ROWCOUNT => (SELECT SEQ4() FROM gt)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be "
                + "constant, found '(SELECT SEQ4() AS \"SEQ4()\" FROM GT AS GT)'", ENGINE_ONLY},
        });
    }

    @Test
    public void aColumnIsEchoedAsItsValue() {
        assertCells(new String[][] {
            {"SELECT 1 FROM TABLE(GENERATOR(ROWCOUNT => (SELECT a FROM gt)))",
                "REFUSED SQL compilation error: | argument 1 to function GENERATOR needs to be "
                + "constant, found '(SELECT 1 AS \"A\" FROM TABLE (GENERATOR(ROWCOUNT => 1, rowCount => 1)))'", ENGINE_ONLY},
        });
    }
}
