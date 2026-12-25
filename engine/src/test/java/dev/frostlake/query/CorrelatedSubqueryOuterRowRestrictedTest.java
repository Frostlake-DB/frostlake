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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A correlated subquery reads the outer row in the ON of its joins and in the body of a derived table of its
 * FROM, and a subquery in HAVING reads the group's own row. Live refuses the shapes it cannot turn into a join:
 * an outer join whose ON reads the outer row, and a derived table that reads it beyond a plain filter. A
 * subquery's reference to a column its grouped query neither groups nor aggregates is refused as the query's
 * own reference would be. Every cell is live-verified.
 */
public class CorrelatedSubqueryOuterRowRestrictedTest extends BaseDatabaseTest {

    private static final String UNSUPPORTED =
        "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position ";

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE h (k INT, w INT)");
        engine.execute("INSERT INTO h VALUES (5, 500), (7, 700)");
    }

    /** Every row, its cells joined by a colon, the rows by a bar; or the refusal on one line. */
    private String answer(final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : engine.executeQuery(sql).getRows()) {
                if (out.length() > 0) {
                    out.append('|');
                }
                for (int i = 0; i < row.getValues().size(); i++) {
                    if (i > 0) {
                        out.append(':');
                    }
                    out.append(row.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage()).replace('\n', '|');
        }
    }

    /** {@code SELECT id, <subquery> FROM fz ORDER BY id}. */
    private String perRow(final String subquery) {
        return answer("SELECT id, " + subquery + " FROM fz ORDER BY id");
    }

    @Test
    public void anOuterJoinWhoseOnReadsTheOuterRowIsRefused() {
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT COUNT(*) FROM g LEFT JOIN h ON h.k = g.id AND h.k = fz.id)"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT SUM(v) FROM g RIGHT JOIN h ON h.k = g.id AND h.w > fz.id)"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT SUM(v) FROM g FULL JOIN h ON h.k = g.id AND h.w > fz.id)"));
        assertEquals(UNSUPPORTED + "12",
            perRow("(SELECT SUM(v) FROM g JOIN h ON h.k = g.id LEFT JOIN h h2 ON h2.k = fz.id)"));
        assertEquals(UNSUPPORTED + "11", perRow("EXISTS (SELECT 1 FROM g LEFT JOIN h ON h.k = g.id AND h.k = fz.id)"));
        assertEquals("5:50|7:null", perRow("(SELECT SUM(v) FROM g LEFT JOIN h ON h.k = g.id WHERE g.id = fz.id)"));
    }

    @Test
    public void aDerivedTableReadingTheOuterRowBeyondAPlainFilterIsRefused() {
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT MAX(x) FROM (SELECT v + fz.id AS x FROM g))"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT MAX(v) FROM (SELECT v FROM g WHERE g.id + fz.id = 10))"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT MAX(v) FROM (SELECT v FROM g WHERE fz.b))"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT MAX(v) FROM (SELECT v FROM g WHERE g.id = fz.id LIMIT 1))"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT MAX(v) FROM (SELECT v FROM g WHERE g.id = fz.id GROUP BY v))"));
        assertEquals(UNSUPPORTED + "12", perRow("(SELECT MAX(v) FROM (SELECT DISTINCT v FROM g WHERE g.id = fz.id))"));
        assertEquals(UNSUPPORTED + "12",
            perRow("(SELECT MAX(v) FROM (SELECT v FROM g WHERE g.id = fz.id UNION ALL SELECT 1))"));
    }
}
