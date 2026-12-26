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
 * The keys of an ASOF JOIN's USING are the columns of its two sides, whatever names the sides answer to: a table with
 * an alias, a table joined with itself, a relation joined of several. They pair as any USING join's keys do.
 */
public class AsofJoinUsingSidesTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE q (k INT, t INT, x VARCHAR)");
        engine.execute("CREATE TABLE r (k INT, t INT, v VARCHAR)");
        engine.execute("CREATE TABLE z (k INT, w INT)");
        engine.execute("INSERT INTO q VALUES (1, 10, 'a'), (1, 20, 'b'), (2, 10, 'c'), (3, 5, 'd'), (NULL, 10, 'n')");
        engine.execute("INSERT INTO r VALUES (1, 5, 'r5'), (1, 15, 'r15'), (2, 11, 'r11'), (2, 7, 'r7'), "
            + "(NULL, 1, 'rn')");
        engine.execute("INSERT INTO z VALUES (1, 100), (2, 200)");
    }

    @Test
    public void aliasedSides() {
        final String matched = "a|r5 ;; b|r15 ;; c|r7 ;; d|null ;; n|null";
        for (final String from : new String[] {
            "q a ASOF JOIN r b MATCH_CONDITION(a.t >= b.t)",
            "q a ASOF JOIN r MATCH_CONDITION(a.t >= r.t)",
            "q ASOF JOIN r b MATCH_CONDITION(q.t >= b.t)",
            "q ASOF JOIN r MATCH_CONDITION(q.t >= r.t)",
            "test_db.test_schema.q a ASOF JOIN test_db.test_schema.r b MATCH_CONDITION(a.t >= b.t)",
            "q \"my a\" ASOF JOIN r \"b b\" MATCH_CONDITION(\"my a\".t >= \"b b\".t)",
            "(SELECT * FROM q) a ASOF JOIN (SELECT * FROM r) b MATCH_CONDITION(a.t >= b.t)",
            "(SELECT k::VARCHAR AS k, t, x FROM q) a ASOF JOIN r b MATCH_CONDITION(a.t >= b.t)"}) {
            assertAnswer(matched, "SELECT x, v FROM " + from + " USING (k) ORDER BY x");
        }
        assertAnswer("1|10|a|5|r5 ;; 1|20|b|15|r15 ;; 2|10|c|7|r7 ;; 3|5|d|null|null ;; null|10|n|null|null",
            "SELECT * FROM q a ASOF JOIN r b MATCH_CONDITION(a.t >= b.t) USING (k) ORDER BY x");
        assertAnswer("a|null ;; b|a ;; c|null ;; d|null ;; n|null",
            "SELECT a.x, b.x FROM q a ASOF JOIN q b MATCH_CONDITION(a.t > b.t) USING (k) ORDER BY 1");
    }

    @Test
    public void severalKeys() {
        engine.execute("INSERT INTO r VALUES (1, 20, 'r20')");
        assertAnswer("a|null ;; b|r20 ;; c|null ;; d|null ;; n|null",
            "SELECT a.x, b.v FROM q a ASOF JOIN r b MATCH_CONDITION(a.t >= b.t) USING (k, t) ORDER BY 1");
    }

    @Test
    public void besideOtherJoins() {
        assertAnswer("a|100|r5|1 ;; b|100|r15|1 ;; c|200|r7|2",
            "SELECT a.x, c.w, b.v, k FROM q a JOIN z c USING (k) ASOF JOIN r b MATCH_CONDITION(a.t >= b.t) USING (k) "
                + "ORDER BY 1");
        assertAnswer("a|100|r5 ;; b|100|r15 ;; c|200|r7 ;; d|null|null ;; n|null|null",
            "SELECT a.x, c.w, b.v FROM q a ASOF JOIN r b MATCH_CONDITION(a.t >= b.t) USING (k) LEFT JOIN z c USING (k) "
                + "ORDER BY 1");
        // A key two relations to the left both show is no key, as in any USING join.
        assertEngineAnswer("REFUSED SQL compilation error: | ambiguous column name 'K'",
            "SELECT a.x FROM q a JOIN z c ON a.k = c.k ASOF JOIN r b MATCH_CONDITION(a.t >= b.t) USING (k)");
    }

    @Test
    public void aKeyASideLacks() {
        engine.execute("CREATE TABLE lacking (t INT)");
        assertAnswer("REFUSED SQL compilation error: | Invalid identifier K",
            "SELECT a.x FROM q a ASOF JOIN lacking b MATCH_CONDITION(a.t >= b.t) USING (k)");
    }
}
