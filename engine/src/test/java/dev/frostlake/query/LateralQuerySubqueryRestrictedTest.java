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
 * A subquery whose FROM joins a lateral query to another relation: {@code (SELECT MAX(l.v) FROM u y, LATERAL
 * (SELECT y.k v) l)}. The lateral query's columns are in scope there as in a statement's own FROM, and the
 * subquery is planned only where it is run once or stands as a join of the query around it. Every cell is
 * live-verified.
 */
public class LateralQuerySubqueryRestrictedTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE t (id VARCHAR, arr ARRAY, n INT)");
        engine.execute("""
            INSERT INTO t
            SELECT 'p1', ARRAY_CONSTRUCT(1,2,3), 2
            UNION ALL SELECT 'p2', ARRAY_CONSTRUCT(3), 3
            UNION ALL SELECT 'p3', ARRAY_CONSTRUCT(), NULL
            """);
        engine.execute("CREATE OR REPLACE TABLE u (k INT, v VARCHAR)");
        engine.execute("INSERT INTO u VALUES (1,'a'),(2,'b'),(3,'c')");
    }

    /** Every row's cells joined on one line, "(0 rows)" for none, or the refusal on one line. */
    private String answer(final String sql) {
        try {
            final ResultSet rs = engine.executeQuery(sql);
            final StringBuilder rows = new StringBuilder();
            while (rs.next()) {
                rows.append(rows.length() > 0 ? " | " : "");
                for (int c = 0; c < rs.getColumns().size(); c++) {
                    rows.append(c > 0 ? ", " : "").append(String.valueOf(rs.getValue(c)));
                }
            }
            return rows.length() > 0 ? rows.toString() : "(0 rows)";
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage()).replace('\n', '|');
        }
    }

    private void verify(final String[][] cells) {
        for (final String[] cell : cells) {
            assertEquals(cell[1], answer(cell[0]), cell[0]);
        }
    }

    /** A LATERAL query that is the FROM's first relation has nothing to its left, and is judged as the derived table it is. */
    @Test
    public void aLateralQueryThatIsTheOnlyRelationIsADerivedTable() {
        verify(new String[][] {
            {"SELECT MAX(v) FROM u y, LATERAL (SELECT y.k v) l",
                "SQL compilation error:|ambiguous column name 'V'"},
            {"SELECT id, (SELECT l.v FROM LATERAL (SELECT x.n v) l) FROM t x ORDER BY 1",
                "p1, 2 | p2, 3 | p3, null"},
            {"SELECT id, (SELECT MAX(l.v) FROM LATERAL (SELECT x.n v) l) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 12"},
            {"SELECT id, EXISTS (SELECT l.v FROM LATERAL (SELECT x.n v) l) FROM t x ORDER BY 1",
                "p1, true | p2, true | p3, true"},
            {"SELECT id, n IN (SELECT l.v FROM LATERAL (SELECT x.n v) l) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 17"},
            {"SELECT id FROM t x WHERE n IN (SELECT l.v FROM LATERAL (SELECT x.n v) l) ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 31"},
            {"SELECT id, (SELECT l.v FROM LATERAL (SELECT x.n v FROM u WHERE k = 1) l) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 12"},
            {"SELECT id, (SELECT l.value FROM LATERAL FLATTEN(INPUT => x.arr) l) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 12"},
            {"SELECT id, (SELECT MAX(l.value) FROM LATERAL FLATTEN(INPUT => x.arr) l) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 12"},
            {"SELECT id, n NOT IN (SELECT l.value FROM LATERAL FLATTEN(INPUT => x.arr) l) FROM t x ORDER BY 1",
                "p1, false | p2, false | p3, true"},
            {"SELECT x.id FROM t x WHERE (SELECT l.v FROM LATERAL (SELECT x.n v) l) > 0 ORDER BY 1",
                "p1 | p2"},
            {"SELECT x.id, (SELECT l.v + 1 FROM LATERAL (SELECT x.n v) l) FROM t x ORDER BY 1",
                "p1, 3 | p2, 4 | p3, null"},
            {"SELECT x.id, (SELECT d.v FROM (SELECT x.n v) d) FROM t x ORDER BY 1",
                "p1, 2 | p2, 3 | p3, null"},
            {"SELECT x.id, (SELECT MAX(d.v) FROM (SELECT x.n v) d) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 14"},
            {"SELECT x.id, x.n IN (SELECT d.v FROM (SELECT x.n v) d) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 21"},
            {"SELECT x.id, (SELECT l.v FROM LATERAL (SELECT x.n v) l WHERE l.v > 2) FROM t x ORDER BY 1",
                "SQL compilation error:|Unsupported subquery type cannot be evaluated at line 1, position 14"},
            {"SELECT x.id, (SELECT l.v FROM LATERAL (SELECT x.n v, 1 w) l) FROM t x ORDER BY 1",
                "p1, 2 | p2, 3 | p3, null"},
            {"SELECT x.id FROM t x WHERE EXISTS (SELECT 1 FROM LATERAL (SELECT x.n v) l WHERE l.v > 2) ORDER BY 1",
                "p2"},
            {"SELECT x.id FROM t x WHERE (SELECT d.v FROM (SELECT x.n v) d) > 0 ORDER BY 1",
                "p1 | p2"},
            {"SELECT x.id, (SELECT d.v + 1 FROM (SELECT x.n v) d) FROM t x ORDER BY 1",
                "p1, 3 | p2, 4 | p3, null"},
            {"SELECT x.id, (SELECT d.v FROM (SELECT x.n v, 1 w) d) FROM t x ORDER BY 1",
                "p1, 2 | p2, 3 | p3, null"},
            {"SELECT x.id, EXISTS (SELECT 1 FROM LATERAL (SELECT x.n v) l) FROM t x ORDER BY 1",
                "p1, true | p2, true | p3, true"},
        });
    }
}
