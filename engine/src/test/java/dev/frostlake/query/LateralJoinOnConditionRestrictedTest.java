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
 * A LATERAL join's ON condition decides which lateral rows pair with each left row. It used to be read for
 * the join's TYPE alone, so every lateral row paired whatever the condition said.
 *
 * <p>How live applies it is not the textbook outer join, and every shape below is live-verified over
 * {@code lat_f (a, b)} holding (1,2) (2,3) (3,4) (4,5) and a lateral {@code (SELECT v FROM lat_g WHERE k = f.a)}
 * that yields 10 and 11 for a = 1, 20 for a = 2, 30 and 31 for a = 3, and nothing for a = 4:
 *
 * <ul>
 *   <li>a LEFT join null-extends a left row the condition leaves unpaired — but only as far as the part of
 *       the condition that reads the lateral side alone (or no column); a conjunct that reads a column of
 *       the left side is judged afterwards over the paired rows, null-extended ones included, and so can
 *       drop a left row outright;</li>
 *   <li>a LEFT join written WITHOUT ON, and a FULL or RIGHT one, answer as the inner join.</li>
 * </ul>
 */
public class LateralJoinOnConditionRestrictedTest extends BaseDatabaseTest {

    private static final String LATERAL = " FROM lat_f f LEFT JOIN LATERAL (SELECT v FROM lat_g WHERE lat_g.k = f.a) l";

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE lat_f (a INT, b INT)");
        engine.execute("INSERT INTO lat_f VALUES (1, 2), (2, 3), (3, 4), (4, 5)");
        engine.execute("CREATE OR REPLACE TABLE lat_g (k INT, v INT)");
        engine.execute("INSERT INTO lat_g VALUES (1, 10), (1, 11), (2, 20), (3, 30), (3, 31)");
    }

    /** The rows a query answers, each as its cells joined by ':', in the query's own order. */
    private String rows(final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final StringBuilder out = new StringBuilder();
        while (rs.next()) {
            if (out.length() > 0) {
                out.append(' ');
            }
            for (int i = 0; i < rs.getColumnCount(); i++) {
                if (i > 0) {
                    out.append(':');
                }
                final Object value = rs.getValue(i);
                out.append(value == null ? "NULL" : String.valueOf(value));
            }
        }
        return out.toString();
    }

    /** LEFT without ON, FULL and RIGHT all answer as the inner join: an empty lateral side drops its left row. */
    @Test
    public void everyOtherOuterSpellingIsTheInnerJoin() {
        assertEquals("1:10 1:11 2:20 3:30 3:31", rows("SELECT f.a, l.v" + LATERAL + " ORDER BY 1, 2"),
            "no ON: a = 4 is dropped");
        assertEquals("1:11 2:20 3:30 3:31", rows("""
            SELECT f.a, l.v FROM lat_f f
              FULL JOIN LATERAL (SELECT v FROM lat_g WHERE lat_g.k = f.a) l ON l.v > 10 ORDER BY 1, 2
            """));
        assertEquals("", rows("""
            SELECT f.a, l.v FROM lat_f f
              FULL JOIN LATERAL (SELECT v FROM lat_g WHERE lat_g.k = f.a) l ON FALSE ORDER BY 1, 2
            """));
        assertEquals("1:10 1:11 2:20 3:30 3:31", rows("""
            SELECT f.a, l.v FROM lat_f f
              FULL JOIN LATERAL (SELECT v FROM lat_g WHERE lat_g.k = f.a) l ON TRUE ORDER BY 1, 2
            """));
        assertEquals("2:20 3:30 3:31", rows("""
            SELECT f.a, l.v FROM lat_f f
              FULL JOIN LATERAL (SELECT v FROM lat_g WHERE lat_g.k = f.a) l ON f.a > 1 ORDER BY 1, 2
            """));
        assertEquals("1:10 1:11 2:20 3:30 3:31", rows("""
            SELECT f.a, l.v FROM lat_f f
              RIGHT JOIN LATERAL (SELECT v FROM lat_g WHERE lat_g.k = f.a) l ORDER BY 1, 2
            """));
    }
}
