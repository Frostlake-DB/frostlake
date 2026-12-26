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

package dev.frostlake.session;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/**
 * The query history lists a statement from its first token where comments open it, the whitespace about them
 * going too; whitespace alone, and a comment after the first token, stay as written.
 */
public class QueryTextLeadingCommentTest extends MeasuredCellsTestSupport {

    private static final String LISTED = "SELECT '[' || QUERY_TEXT || ']' FROM "
        + "TABLE(INFORMATION_SCHEMA.QUERY_HISTORY_BY_SESSION(RESULT_LIMIT => 10)) WHERE QUERY_ID = LAST_QUERY_ID()";

    private void assertListed(final String expected, final String statement) {
        engine.execute(statement);
        assertAnswer("[" + expected + "]", LISTED);
    }

    @Test
    public void leadingCommentsAreNotListed() {
        assertListed("select 5", "/* c1 */ select 5");
        assertListed("select 6", "-- c2\nselect 6");
        assertListed("select 10", "// c6\nselect 10");
        assertListed("select 8", "  /* a */ /* b */  -- c\n  select 8");
        assertListed("select 16", "/* c */\n  select 16");
        assertListed("select 17", "/* c */ /*+ hint */ select 17");
    }

    @Test
    public void everyKindOfStatementIsListedSo() {
        assertListed("CREATE OR REPLACE TABLE hq (a INT)", "/* c7 */ CREATE OR REPLACE TABLE hq (a INT)");
        assertListed("EXECUTE IMMEDIATE 'select 18'", "/* c */ EXECUTE IMMEDIATE 'select 18'");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'NOSUCHCOL'",
            "/* c8 */ select nosuchcol");
        assertAnswer("[select nosuchcol]", LISTED);
    }

    @Test
    public void whitespaceAloneAndLaterCommentsStay() {
        assertListed("   select 13", "   select 13");
        // The answer reads a newline as " | ".
        assertListed(" |  | select 14", "\n\nselect 14");
        assertListed("select /* mid */ 7 /* tail */", "select /* mid */ 7 /* tail */");
        assertListed("select 9 -- trailing", "select 9 -- trailing");
        assertListed("EXECUTE IMMEDIATE '/* in */ select 19'", "EXECUTE IMMEDIATE '/* in */ select 19'");
    }
}
