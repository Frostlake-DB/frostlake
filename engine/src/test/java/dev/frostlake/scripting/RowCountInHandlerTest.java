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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/** A DML statement written directly in an exception handler sets SQLROWCOUNT and SQLFOUND, as one in a body does. */
public class RowCountInHandlerTest extends MeasuredCellsTestSupport {

    @Test
    public void theHandlersOwnStatementIsCounted() {
        engine.execute("CREATE TABLE t (a INT)");
        assertEquals("2", answer("""
            EXECUTE IMMEDIATE $$BEGIN SELECT 1/0; EXCEPTION WHEN OTHER THEN
              INSERT INTO t VALUES (1), (2); RETURN SQLROWCOUNT; END$$"""));
        assertEquals("true", answer("""
            EXECUTE IMMEDIATE $$BEGIN SELECT 1/0; EXCEPTION WHEN OTHER THEN
              DELETE FROM t WHERE a = 1; RETURN SQLFOUND; END$$"""));
        assertEquals("2", answer("SELECT a FROM t"));
    }
}
