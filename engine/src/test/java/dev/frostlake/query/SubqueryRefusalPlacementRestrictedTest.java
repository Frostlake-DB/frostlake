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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Where a refusal raised inside a subquery is placed: at its place in the STATEMENT, however the subquery is
 * compiled or run (live-verified).
 *
 * <p>A subquery runs from its own text, so a place read off its own parse tree counts from where that text
 * begins. The QUALIFY-without-a-window refusal and the grouped select-list refusal both anchor on a token, and
 * both now add the place the subquery's text starts at — in a select item, a WHERE, an IN, an EXISTS, a HAVING,
 * nested one inside another, and in a view's body — while a query read straight from the statement's own tree,
 * a derived table or a CTE, keeps the place it already had. A HAVING's condition, a join's ON condition and an
 * ORDER BY key place what they raise while rows are read, as a WHERE's does.
 */
public class SubqueryRefusalPlacementRestrictedTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (1, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (1, 10), (5, 50)");
        engine.execute("CREATE OR REPLACE TABLE q (v INT)");
        engine.execute("INSERT INTO q VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE t (a INT, b INT)");
        engine.execute("CREATE OR REPLACE TABLE full_t (a INT, b INT)");
        engine.execute("INSERT INTO full_t VALUES (1, 2), (3, 4)");
    }

    private String answer(final String sql) {
        try {
            final ResultSet rs = engine.executeQuery(sql);
            return "ACCEPTED " + rs.getRowCount();
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage()).replace('\n', '|');
        }
    }

    /** An ORDER BY key's subquery that live cannot evaluate is refused at its SELECT. */
    @Test
    public void anOrderByKeysSubqueryIsPlaced() {
        assertEquals("SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 28",
            answer("SELECT id FROM fz ORDER BY (SELECT v FROM g WHERE g.id = fz.id)"));
    }
}
