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

package dev.frostlake.udf;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * A SQL function's query body that does not read is refused at its first word and at what its brackets hold: the token
 * after the first of them, a bracketed stage of each predicate an AND joins, and the parenthesis an operator is left
 * before.
 */
public class SqlUdfBracketBodyLinesTest extends MeasuredCellsTestSupport {

    @Test
    public void theTokenAfterTheFirstBracketIsNamed() {
        engine.execute("CREATE TABLE t (a INT)");
        assertAnswer("REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at position 1 "
            + "unexpected 'SELECT'. | syntax error line 1 at position 14 unexpected 'a'.",
            "CREATE FUNCTION fbody(a INT) RETURNS INT AS $$SELECT UPPER(a) FROM$$");
        assertAnswer("REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at position 1 "
            + "unexpected 'SELECT'. | syntax error line 1 at position 9 unexpected '1'.",
            "CREATE FUNCTION fbody(a INT) RETURNS INT AS $$SELECT (1) FROM$$");
        assertAnswer("REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at position 1 "
            + "unexpected 'SELECT'. | syntax error line 1 at position 9 unexpected '1'. | syntax error line 1 at "
            + "position 13 unexpected ')'.",
            "CREATE FUNCTION fbody(a INT) RETURNS INT AS $$SELECT (1) +$$");
        assertEngineAnswer("REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at position 1 "
            + "unexpected 'SELECT'. | syntax error line 1 at position 12 unexpected '1'. | syntax error line 1 at "
            + "position 16 unexpected ')'.",
            "CREATE FUNCTION fbody(a INT) RETURNS INT AS $$SELECT ABS(1) +$$");
    }

    @Test
    public void everyBracketedStageIsNamed() {
        engine.execute("CREATE TABLE t (a INT)");
        assertAnswer("REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at position 1 "
            + "unexpected 'SELECT'. | syntax error line 1 at position 28 unexpected '@st'. | syntax error line 1 "
            + "at position 42 unexpected '@st'. | syntax error line 1 at position 46 unexpected ')'.",
            "CREATE FUNCTION fbody(a INT) RETURNS INT AS $$SELECT 1 FROM t WHERE a = (@st) AND a = (@st)$$");
        assertEngineAnswer("REFUSED Compilation of SQL UDF failed: SQL compilation error: | syntax error line 1 at position 1 "
            + "unexpected 'SELECT'. | syntax error line 1 at position 28 unexpected '@st'. | syntax error line 1 "
            + "at position 32 unexpected ')'.",
            "CREATE FUNCTION fbody(a INT) RETURNS INT AS $$SELECT 1 FROM t WHERE a = (@st)$$");
    }
}
