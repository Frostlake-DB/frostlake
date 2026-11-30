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
package dev.frostlake.parser;

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A task's COMMENT written without its {@code =}: a syntax error in a CREATE TASK, a CREATE OR ALTER TASK and an
 * ALTER TASK's SET alike. It is refused at the token after the COMMENT where the COMMENT opens the properties or
 * follows a comma, and at the COMMENT itself where it follows another property with no comma, a warehouse among
 * them; any other property without its {@code =} is refused at its value wherever it stands (all live-verified).
 */
public class TaskCommentWithoutEqualsTest extends MeasuredCellsTestSupport {

    @Test
    public void aCommentWithoutItsEqualsIsRefused() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 50 unexpected "
                + "'COMMENT'.",
            "CREATE OR REPLACE TASK tk2 SCHEDULE = '60 MINUTE' COMMENT 'c' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected ''c''.",
            "CREATE OR REPLACE TASK tk2 COMMENT 'c' SCHEDULE = '60 MINUTE' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 48 unexpected "
                + "'COMMENT'.",
            "CREATE OR ALTER TASK tk3 SCHEDULE = '60 MINUTE' COMMENT 'c' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected ''c''.",
            "ALTER TASK tk1 SET COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 23 unexpected 'tg1'. | "
                + "syntax error line 1 at position 33 unexpected 'COMMENT'.",
            "ALTER TASK tk1 SET TAG tg1 = 'x' COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET SCHEDULE = '5 MINUTE' COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected ''c''.",
            "ALTER TASK tk1 SET COMMENT 'c', SCHEDULE = '5 MINUTE'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 23 unexpected 'tg1'.",
            "ALTER TASK tk1 SET TAG tg1 = 'x' COMMENT = 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 50 unexpected ''c''.",
            "ALTER TASK tk1 SET SCHEDULE = '5 MINUTE', COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected ''5 "
                + "MINUTE''.",
            "ALTER TASK tk1 SET COMMENT = 'c' SCHEDULE '5 MINUTE'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected ''c''.",
            "ALTER TASK tk1 SET COMMENT = 'c' FOO 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 54 unexpected '5'.",
            "ALTER TASK tk1 SET COMMENT = 'c' USER_TASK_TIMEOUT_MS 5");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 28 unexpected ''5 "
                + "MINUTE''.",
            "ALTER TASK tk1 SET SCHEDULE '5 MINUTE'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected '5'.",
            "ALTER TASK tk1 SET USER_TASK_TIMEOUT_MS 5");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 55 unexpected '5'.",
            "ALTER TASK tk1 SET COMMENT = 'c', USER_TASK_TIMEOUT_MS 5");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected 'x'.",
            "ALTER TASK tk1 SET COMMENT = 'c' WAREHOUSE x");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 59 unexpected ''c''.",
            "CREATE OR REPLACE TASK tk2 SCHEDULE = '60 MINUTE', COMMENT 'c' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 50 unexpected ''60 "
                + "MINUTE''.",
            "CREATE OR REPLACE TASK tk2 COMMENT = 'c' SCHEDULE '60 MINUTE' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 44 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET USER_TASK_TIMEOUT_MS = 5 COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET WAREHOUSE = x COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected "
                + "'COMMENT'.",
            "CREATE OR REPLACE TASK tk2 WAREHOUSE = x COMMENT 'c' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 56 unexpected ''c''.",
            "CREATE OR REPLACE TASK tk2 WITH TAG (tg1 = 'x') COMMENT 'c' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 64 unexpected "
                + "'COMMENT'.",
            "CREATE OR REPLACE TASK tk2 WAREHOUSE = x SCHEDULE = '60 MINUTE' COMMENT 'c' AS SELECT 1");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected ''c''.",
            "ALTER TASK tk1 SET WAREHOUSE = x, COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 66 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET SCHEDULE = '5 MINUTE' USER_TASK_TIMEOUT_MS = 5 COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 67 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET SCHEDULE = '5 MINUTE', USER_TASK_TIMEOUT_MS = 5 COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET SCHEDULE = '5 MINUTE' COMMENT");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET SCHEDULE = '5 MINUTE' COMMENT 5");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 26 unexpected '<EOF>'.",
            "ALTER TASK tk1 SET COMMENT");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET T_G = 'x' COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET T_G     = 'x' COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET QUERY_TAG = 'x' COMMENT 'c'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected "
                + "'COMMENT'.",
            "ALTER TASK tk1 SET CONFIG = '{}' COMMENT 'c'");
    }

    @Test
    public void aCommentWithItsEqualsIsTaken() {
        assertAnswer("Task TK_CM successfully created.",
            "CREATE OR REPLACE TASK tk_cm SCHEDULE = '60 MINUTE' COMMENT = 'c' AS SELECT 1");
        assertAnswer("Statement executed successfully.", "ALTER TASK tk_cm SET COMMENT = 'd'");
        assertAnswer("Statement executed successfully.", "ALTER TASK tk_cm SET SCHEDULE = '5 MINUTE' COMMENT = 'e'");
        assertAnswer("Statement executed successfully.", "ALTER TASK tk_cm SET SCHEDULE = '5 MINUTE', COMMENT = 'f'");
    }
}
