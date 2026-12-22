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
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CURRENT_ROLE_TYPE(): the kind of the session's primary role, {@code ROLE} for an account role, which is what a
 * session outside an application always acts as. It takes no argument.
 */
public class CurrentRoleTypeTest extends BaseDatabaseTest {
    @Test
    public void anAccountRoleIsARole() {
        assertEquals("[ROLE, false]",
            StatementAnswers.firstRowOf(engine, "SELECT CURRENT_ROLE_TYPE(), CURRENT_ROLE_TYPE() IS NULL").toString());
        engine.execute("CREATE TABLE crt (a INT)");
        engine.execute("INSERT INTO crt VALUES (1), (2)");
        assertEquals("[2]", StatementAnswers.firstRowOf(engine,
            "SELECT COUNT(*) FROM crt WHERE CURRENT_ROLE_TYPE() = 'ROLE'").toString(), "the same answer on every row");
    }

    @Test
    public void anArgumentIsOneTooMany() {
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "too many arguments for function [CURRENT_ROLE_TYPE(1)] expected 0, got 1",
            StatementAnswers.refusalOf(engine, "SELECT CURRENT_ROLE_TYPE(1)"));
        assertEquals("SQL compilation error: error line 1 at position 7\n"
            + "too many arguments for function [CURRENT_ROLE_TYPE(null)] expected 0, got 1",
            StatementAnswers.refusalOf(engine, "SELECT CURRENT_ROLE_TYPE(NULL)"));
    }
}
