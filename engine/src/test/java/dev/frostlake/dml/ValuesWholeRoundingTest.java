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

package dev.frostlake.dml;

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A CEIL or a ROUND of one constant whose value is already whole folds in a VALUES item and is taken; one of a
 * fractional value is still refused as an expression VALUES does not take (live-verified).
 */
public class ValuesWholeRoundingTest extends BaseDatabaseTest {

    private String cell(final String sql) {
        return String.valueOf(engine.execute(sql).getResultSets().get(0).getRows().get(0).getValues().get(0));
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql);
            }
        }).getMessage();
    }

    @Test
    public void aWholeArgumentFolds() {
        assertEquals("2", cell("SELECT * FROM VALUES (CEIL(2))"));
        assertEquals("7", cell("SELECT * FROM VALUES (ROUND(7))"));
        assertEquals("2", cell("SELECT * FROM VALUES (CEIL(2.0))"));
        assertEquals("2", cell("SELECT * FROM VALUES (CEIL(1.5::NUMBER(10,0)))"));
    }

    @Test
    public void aFractionalArgumentIsStillRefused() {
        assertEquals("SQL compilation error:\nInvalid expression [CEIL(1.5)] in VALUES clause",
            refusal("SELECT * FROM VALUES (CEIL(1.5))"));
        assertEquals("SQL compilation error:\nInvalid expression [CEIL(CAST(1.0E308 AS NUMBER(38,0)))] in VALUES clause",
            refusal("SELECT * FROM VALUES (CEIL(1e308::NUMBER(38,0)))"));
    }
}
