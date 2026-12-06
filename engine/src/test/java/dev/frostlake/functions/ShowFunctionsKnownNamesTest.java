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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.Row;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * SHOW FUNCTIONS lists the account's row of every built-in name the engine knows, one it knows outside its dispatch
 * table included: COUNT_INTERNAL, which only the planner may call, is listed with the account's flags and signature.
 */
public class ShowFunctionsKnownNamesTest extends BaseDatabaseTest {

    @Test
    public void countInternalIsListed() {
        final List<Row> rows = engine.execute("SHOW FUNCTIONS LIKE 'COUNT_INTERNAL'").getResultSets().get(0).getRows();
        assertEquals(1, rows.size());
        assertEquals("COUNT_INTERNAL", rows.get(0).getValues().get(1));
        assertEquals("COUNT_INTERNAL(ANY) RETURN NUMBER", rows.get(0).getValues().get(8));
    }
}
