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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.BaseDatabaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * A grouped query's ORDER BY key may not hold a subquery of its own, but a subquery an aggregate call takes as
 * its argument is computed with the aggregate: an uncorrelated one is answered, and a correlated one is judged by
 * the correlation rules, refused as an unsupported subquery where they refuse it. A subquery outside every
 * aggregate keeps the not-a-valid-order-by refusal, which also outranks an aggregated one beside it. A subquery
 * that is a call's whole argument list is placed at its opening parenthesis, anywhere else at its SELECT (all
 * live-verified).
 */
public class GroupedOrderKeyAggregatedSubqueryRestrictedTest extends BaseDatabaseTest {

    private static final String CORRELATED = "(SELECT MAX(fz.id + g.v) FROM g)";

    @Override
    protected void setupTest() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
    }

    private String refusal(final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }).getMessage();
    }

    private static String unsupportedAt(final int position) {
        return "SQL compilation error:\nUnsupported subquery type cannot be evaluated at line 1, position " + position;
    }

    @Test
    public void aCorrelatedSubqueryAnAggregateTakesIsJudgedByTheCorrelationRules() {
        assertEquals(unsupportedAt(41), refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(" + CORRELATED + ")"));
        assertEquals(unsupportedAt(41), refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(" + CORRELATED + ") + 1"));
        assertEquals(unsupportedAt(41), refusal("SELECT b FROM fz GROUP BY b ORDER BY SUM(" + CORRELATED + ")"));
        assertEquals(unsupportedAt(43), refusal("SELECT b FROM fz GROUP BY b ORDER BY COUNT(" + CORRELATED + ")"));
        assertEquals(unsupportedAt(47), refusal("SELECT b FROM fz GROUP BY b ORDER BY ANY_VALUE(" + CORRELATED + ")"));
        assertEquals(unsupportedAt(41),
            refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX((SELECT g.v FROM g WHERE g.id = fz.id))"));
        assertEquals(unsupportedAt(41),
            refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(" + CORRELATED + ") DESC NULLS LAST"));
        assertEquals(unsupportedAt(53),
            refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(fz.id), MAX(" + CORRELATED + ")"));
        assertEquals(unsupportedAt(43), refusal("SELECT b FROM fz GROUP BY ALL ORDER BY MAX(" + CORRELATED + ")"));
    }

    @Test
    public void theRefusalIsPlacedWhereTheSubqueryArgumentBegins() {
        assertEquals(unsupportedAt(50), refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(fz.id + " + CORRELATED + ")"));
        assertEquals(unsupportedAt(52),
            refusal("SELECT b FROM fz GROUP BY b ORDER BY COUNT(DISTINCT " + CORRELATED + ")"));
        assertEquals(unsupportedAt(45), refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(ABS(" + CORRELATED + "))"));
        assertEquals(unsupportedAt(41), refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX((" + CORRELATED + "))"));
        assertEquals(unsupportedAt(42), refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(" + CORRELATED + " + 1)"));
        assertEquals(unsupportedAt(41),
            refusal("SELECT b FROM fz GROUP BY b ORDER BY MAX(SELECT MAX(fz.id + g.v) FROM g)"));
        assertEquals(unsupportedAt(14), refusal("SELECT b, MAX(" + CORRELATED + ") FROM fz GROUP BY b"));
        assertEquals(unsupportedAt(14), refusal("SELECT b, MAX(SELECT MAX(fz.id + g.v) FROM g) FROM fz GROUP BY b"));
    }

    /** Outside ORDER BY too: a subquery that is a call's whole argument list is placed at its parenthesis. */
    @Test
    public void aCallsWholeSubqueryArgumentIsPlacedAtItsParenthesis() {
        assertEquals(unsupportedAt(11), refusal("SELECT ABS(" + CORRELATED + ") FROM fz"));
        assertEquals(unsupportedAt(11), refusal("SELECT ABS((" + CORRELATED + ")) FROM fz"));
        assertEquals(unsupportedAt(12), refusal("SELECT ABS( " + CORRELATED + " ) FROM fz"));
        assertEquals(unsupportedAt(23), refusal("SELECT ARRAY_CONSTRUCT(" + CORRELATED + ") FROM fz"));
        assertEquals(unsupportedAt(11), refusal("SELECT MAX(" + CORRELATED + ") OVER () FROM fz"));
        assertEquals(unsupportedAt(28), refusal("SELECT id FROM fz WHERE ABS(" + CORRELATED + ") > 0"));
        assertEquals(unsupportedAt(31), refusal("SELECT id FROM fz ORDER BY ABS(" + CORRELATED + ")"));
        assertEquals(unsupportedAt(11), refusal("SELECT ABS((SELECT g.v FROM g WHERE g.id = fz.id)) FROM fz"));
        assertEquals(unsupportedAt(11),
            refusal("SELECT ABS((SELECT MAX(fz.id + g.v) FROM g UNION ALL SELECT 1)) FROM fz"));
        assertEquals(unsupportedAt(11),
            refusal("SELECT ABS((WITH w AS (SELECT 1 AS x) SELECT MAX(fz.id + w.x) FROM w)) FROM fz"));
        assertEquals(unsupportedAt(11), refusal("SELECT ABS(" + CORRELATED + ") FROM fz WHERE 1 = 0"));
    }

    /** Beside another argument, as an operand, under CAST or unparenthesised, it is placed at its SELECT. */
    @Test
    public void anyOtherSubqueryIsPlacedAtItsSelect() {
        assertEquals(unsupportedAt(11), refusal("SELECT ABS(SELECT MAX(fz.id + g.v) FROM g) FROM fz"));
        assertEquals(unsupportedAt(11), refusal("SELECT ABS(SELECT MAX(fz.id + g.v) FROM g) FROM fz WHERE 1 = 0"));
        assertEquals(unsupportedAt(12), refusal("SELECT ABS(" + CORRELATED + " + 1) FROM fz"));
        assertEquals(unsupportedAt(20), refusal("SELECT GREATEST(1, " + CORRELATED + ") FROM fz"));
        assertEquals(unsupportedAt(17), refusal("SELECT GREATEST(" + CORRELATED + ", 1) FROM fz"));
        assertEquals(unsupportedAt(12), refusal("SELECT NVL(" + CORRELATED + ", 0) FROM fz"));
        assertEquals(unsupportedAt(13), refusal("SELECT CAST(" + CORRELATED + " AS INT) FROM fz"));
        assertEquals(unsupportedAt(8), refusal("SELECT " + CORRELATED + "::INT FROM fz"));
        assertEquals(unsupportedAt(8), refusal("SELECT (" + CORRELATED + ") FROM fz"));
        assertEquals(unsupportedAt(12), refusal("SELECT 1 + (" + CORRELATED + ") FROM fz"));
        assertEquals(unsupportedAt(18), refusal("SELECT IFF(TRUE, (SELECT g.v FROM g WHERE g.id = fz.id), 0) FROM fz"));
    }
}
