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
 * A keyword that opens a statement elsewhere and may name a property - CALL, BEGIN, DECLARE, DESC, LET - is read after a
 * CREATE's options as the next property's name, never as the statement it opens: the token after it is refused where
 * the '=' belongs (live-verified).
 */
public class TableTailCallWordTest extends MeasuredCellsTestSupport {

    @Test
    public void callIsAPropertyName() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL p.q",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL CALL",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'CALL'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL p()",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'. | "
                + "syntax error line 1 at position 41 unexpected '('."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL p() x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'. | "
                + "syntax error line 1 at position 41 unexpected '('."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL p(1) x y",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'. | "
                + "syntax error line 1 at position 41 unexpected '('."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL p(",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'. | "
                + "syntax error line 1 at position 41 unexpected '('."},
            {"CREATE OR REPLACE TABLE t1 (a INT) COMMENT = 'c' CALL p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 54 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) CALL = 1",
                "REFUSED SQL compilation error: | invalid property 'CALL' for 'TABLE'"},
            {"CREATE OR REPLACE SEQUENCE s1 CALL p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 35 unexpected 'p'."},
        });
    }

    @Test
    public void otherStatementKeywordsAreNamesToo() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) BEGIN p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 41 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) DECLARE p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) DESC p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) LET p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 39 unexpected 'p'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) RETURN p() x",
                "REFUSED SQL compilation error: | syntax error line 1 at position 42 unexpected 'p'. | "
                + "syntax error line 1 at position 43 unexpected '('."},
        });
    }

    @Test
    public void aClauseKeywordKeepsItsClause() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE t1 (a INT) COPY p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 40 unexpected 'p'. | "
                + "syntax error line 1 at position 41 unexpected '<EOF>'."},
            {"CREATE OR REPLACE TABLE t1 (a INT) COMMENT p",
                "REFUSED SQL compilation error: | syntax error line 1 at position 43 unexpected 'p'."},
        });
    }
}
