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

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An arithmetic operation or a {@code ||} beside the word NULL is NULL whatever its other operand holds, a cast that
 * would fail included, outside VALUES as inside them (live-verified).
 */
public class NullWordFoldTest extends BaseDatabaseTest {

    private Object value(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValues().get(0);
    }

    @Test
    public void theFailingCastIsNeverRun() {
        assertNull(value("SELECT NULL + 'abc'::INT"));
        assertNull(value("SELECT 'abc'::INT * NULL"));
        assertNull(value("SELECT NULL || TO_NUMBER('x')"));
    }

    @Test
    public void withoutTheNullTheCastStillFails() {
        assertEquals("Numeric value 'abc' is not recognized", assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery("SELECT 'abc'::INT + 1");
            }
        }).getMessage());
    }
}
