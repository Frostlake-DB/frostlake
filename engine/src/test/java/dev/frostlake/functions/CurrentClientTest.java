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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** CURRENT_CLIENT() — a fixed, stable client identifier string for the engine. */
public class CurrentClientTest extends BaseDatabaseTest {

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void returnsTheStableClientIdentifier() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the client identity differs on live Snowflake");
        assertEquals("Frostlake", scalar("SELECT CURRENT_CLIENT()"));
    }

    /** The function takes no argument: one is one too many, a NULL as any other, and what it answers is never NULL. */
    @Test
    public void anArgumentIsOneTooMany() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [CURRENT_CLIENT(1)] expected 0, got 1",
            StatementAnswers.refusalOf(engine, "SELECT CURRENT_CLIENT(1)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [CURRENT_CLIENT(null)] expected 0, got 1",
            StatementAnswers.refusalOf(engine, "SELECT CURRENT_CLIENT(NULL)"));
        assertEquals(
            "[false]",
            StatementAnswers.firstRowOf(engine, "SELECT CURRENT_CLIENT() IS NULL").toString());
    }
}
