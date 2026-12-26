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
import dev.frostlake.BuildInfo;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** CURRENT_VERSION() — the running engine version, sourced from BuildInfo so it tracks the build. */
public class CurrentVersionTest extends BaseDatabaseTest {

    private Object scalar(final String sql) {
        return engine.executeQuery(sql).getRows().get(0).getValue(0);
    }

    @Test
    public void returnsANonNullVersion() {
        assertNotNull(scalar("SELECT CURRENT_VERSION()"));
    }

    @Test
    public void matchesBuildInfoVersion() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the version identity differs on live Snowflake");
        assertEquals(BuildInfo.version(), scalar("SELECT CURRENT_VERSION()"));
    }

    /** The function takes no argument: one is one too many, a NULL as any other, and what it answers is never NULL. */
    @Test
    public void anArgumentIsOneTooMany() {
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [CURRENT_VERSION(1)] expected 0, got 1",
            StatementAnswers.refusalOf(engine, "SELECT CURRENT_VERSION(1)"));
        assertEquals(
            "SQL compilation error: error line 1 at position 7\n"
                + "too many arguments for function [CURRENT_VERSION(null)] expected 0, got 1",
            StatementAnswers.refusalOf(engine, "SELECT CURRENT_VERSION(NULL)"));
        assertEquals(
            "[false]",
            StatementAnswers.firstRowOf(engine, "SELECT CURRENT_VERSION() IS NULL").toString());
    }
}
