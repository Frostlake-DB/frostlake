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
 * A NOT IN beside a NULL test of the block's own variable: a test that is FALSE by the value the variable holds
 * leaves none planned.
 */
public class BlockNullTestedAntiJoinTest extends MeasuredCellsTestSupport {

    @Test
    public void besideANullTest() {
        engine.execute("CREATE TABLE q (g INT, k INT)");
        engine.execute("INSERT INTO q VALUES (0, 1), (0, NULL), (1, 2)");
        assertAnswer("false",
            "EXECUTE IMMEDIATE $$DECLARE n INT DEFAULT 1; r BOOLEAN; BEGIN r := n IS NULL AND 1 NOT IN (SELECT k "
            + "FROM q WHERE g = 0); RETURN r; END$$");
        assertAnswer("false",
            "EXECUTE IMMEDIATE $$DECLARE n INT DEFAULT 1; r BOOLEAN; BEGIN r := :n IS NULL AND 1 NOT IN (SELECT k "
            + "FROM q WHERE g = 0); RETURN r; END$$");
        assertEngineAnswer("REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 47 : SQL compilation error: "
            + "| Unsupported subquery type cannot be evaluated at line 1, position 60",
            "EXECUTE IMMEDIATE $$DECLARE n INT DEFAULT 1; r BOOLEAN; BEGIN r := n IS NOT NULL AND 1 NOT IN (SELECT k "
            + "FROM q WHERE g = 0); RETURN r; END$$");
        assertEngineAnswer("REFUSED Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 37 : SQL compilation error: "
            + "| Unsupported subquery type cannot be evaluated at line 1, position 56",
            "EXECUTE IMMEDIATE $$DECLARE n INT; r BOOLEAN; BEGIN r := n IS NULL AND 1 NOT IN (SELECT k FROM q WHERE "
            + "g = 0); RETURN r; END$$");
    }
}
