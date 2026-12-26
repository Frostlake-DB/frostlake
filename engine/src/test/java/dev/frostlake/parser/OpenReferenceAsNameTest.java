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
 * The word IDENTIFIER before parentheses that hold no whole reference, where a statement reads it as the object's own
 * name: the parentheses are a signature of COMMENT ON TABLE, USER, ALERT and NOTEBOOK, refused at the value a type
 * holds, an empty pair is judged as the statement runs, and an added row access policy is refused at both
 * parentheses. The reference an EXISTS's query reads is refused at the EXISTS's own ')'.
 */
public class OpenReferenceAsNameTest extends MeasuredCellsTestSupport {

    @Test
    public void aSignatureIsRefusedAtItsValue() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 33 unexpected ''a''.",
            "COMMENT ON USER IDENTIFIER(UPPER('a')) IS 'x'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected ''a''.",
            "COMMENT ON ALERT IDENTIFIER(UPPER('a')) IS 'x'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 37 unexpected ''a''.",
            "COMMENT ON NOTEBOOK IDENTIFIER(UPPER('a')) IS 'x'");
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 34 unexpected ''a''.",
            "COMMENT ON TABLE IDENTIFIER(UPPER('a')) IS 'x'");
    }

    @Test
    public void anEmptyPairIsJudgedAsTheStatementRuns() {
        assertAnswer("REFUSED Unsupported feature 'TOK_UDF_TARGET'.",
            "COMMENT ON TABLE IDENTIFIER() IS 'x'");
        assertAnswer("REFUSED SQL compilation error: | Warehouse 'IDENTIFIER' does not exist or not authorized. Your "
            + "primary role <ROLE> must have at least one privilege granted on WAREHOUSE IDENTIFIER.",
            "COMMENT ON WAREHOUSE IDENTIFIER() IS 'x'");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 27 unexpected ')'.",
            "COMMENT ON VIEW IDENTIFIER() IS 'x'");
    }

    @Test
    public void anAddedPolicyIsRefusedAtBothParentheses() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 47 unexpected '('. | syntax error "
            + "line 1 at position 53 unexpected '('.",
            "ALTER TABLE tt ADD ROW ACCESS POLICY IDENTIFIER(UPPER('rap1')) ON (a)");
    }

    @Test
    public void anExistsNamesItsOwnParenthesis() {
        assertAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 52 unexpected ','. | syntax error "
            + "line 1 at position 59 unexpected ')'.",
            "SELECT 1 WHERE EXISTS (SELECT 1 FROM IDENTIFIER('t1', 't2'))");
        assertEngineAnswer("REFUSED SQL compilation error: | syntax error line 1 at position 29 unexpected ','. | syntax error "
            + "line 1 at position 35 unexpected ')'.",
            "SELECT 1 FROM IDENTIFIER('t1', 't2')");
    }
}
