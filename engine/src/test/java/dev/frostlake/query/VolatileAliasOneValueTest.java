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

import dev.frostlake.storage.Row;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A select item that draws anew each time it is computed - RANDOM, UNIFORM, UUID_STRING, RANDSTR, and the SEQ
 * functions, which number the rows - has one value a row whatever reads its alias: a window in the select list or in
 * the QUALIFY, the QUALIFY's predicate, a WHERE, an ORDER BY, a GROUP BY and the items written over it read the value
 * the row shows.
 */
public class VolatileAliasOneValueTest extends MeasuredCellsTestSupport {

    private static final String[] DRAWN = {"SEQ1()", "SEQ2()", "SEQ4()", "SEQ8()", "RANDOM()",
        "UNIFORM(1, 1000000000, RANDOM())", "UUID_STRING()", "RANDSTR(12, RANDOM())"};

    /** What the queries read, forty rows each: what stands before the SELECT, and the FROM clause. */
    private static final String[][] RELATIONS = {
        {"", "t"},
        {"WITH b AS (SELECT id FROM t WHERE id >= 0) ", "b"},
        {"", "TABLE(GENERATOR(ROWCOUNT => 40))"},
        {"WITH b AS (SELECT id FROM h UNION ALL SELECT id FROM h) ", "b"},
        {"", "(SELECT id FROM t) x JOIN (SELECT id AS j FROM t) y ON x.id = y.j"}};

    private static final String HALF = "MOD(ABS(HASH(s)), 2) = 0";
    private static final String RANKED = "(SELECT *, RANK() OVER (ORDER BY HASH(s)) AS r FROM (@))";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t AS SELECT SEQ4() * 3 AS id FROM TABLE(GENERATOR(ROWCOUNT => 40))");
        engine.execute("CREATE TABLE h AS SELECT SEQ4() * 3 AS id FROM TABLE(GENERATOR(ROWCOUNT => 20))");
    }

    private static String over(final String query, final String drawn, final String[] relation) {
        return relation[0] + query.replace("DRAWN", drawn).replace("REL", relation[1]);
    }

    /**
     * Asserts, for every drawing item over every relation, how many rows a query answers, that no two show one value
     * of S and that each fulfils a condition over what it shows.
     */
    private void assertShown(final String query, final String rows, final String condition) {
        assertShown(query, rows, condition, "(@)");
    }

    private void assertShown(final String query, final String rows, final String condition, final String around) {
        for (final String[] relation : RELATIONS) {
            for (final String drawn : DRAWN) {
                final String asked = over(query, drawn, relation);
                assertEquals("[[true, true, true]]", engine.executeQuery("SELECT COUNT(*) " + rows + ", COUNT(*) ="
                    + " COUNT(DISTINCT s), COUNT(*) = COUNT_IF(" + condition + ") FROM "
                    + around.replace("@", asked)).getRows().toString(), asked);
            }
        }
    }

    @Test
    public void aWindowInTheQualifyReadsTheValueShown() {
        assertShown("SELECT DRAWN AS s FROM REL QUALIFY ROW_NUMBER() OVER (ORDER BY s) > 0", "= 40", "TRUE");
        assertShown("SELECT DRAWN AS s FROM REL QUALIFY COUNT(*) OVER (PARTITION BY s) = 1", "= 40", "TRUE");
        assertShown("SELECT DRAWN AS s FROM REL QUALIFY s = MAX(s) OVER ()", "= 1", "TRUE");
        assertShown("SELECT DRAWN AS s FROM REL QUALIFY HASH(s) = MAX(HASH(s)) OVER ()", "= 1", "TRUE");
        assertShown("SELECT DRAWN AS s, RANK() OVER (ORDER BY HASH(s)) AS k FROM REL"
            + " QUALIFY RANK() OVER (ORDER BY HASH(s)) = k", "= 40", "k = r", RANKED);
        assertShown("SELECT DRAWN AS s, HASH(s) AS n FROM REL QUALIFY ROW_NUMBER() OVER (PARTITION BY n ORDER BY s) = 1",
            "= 40", "n = HASH(s)");
        assertShown("SELECT DRAWN AS s FROM REL WHERE s IS NOT NULL QUALIFY ROW_NUMBER() OVER (ORDER BY s) > 0",
            "= 40", "TRUE");
        assertShown("SELECT DISTINCT DRAWN AS s FROM REL QUALIFY ROW_NUMBER() OVER (ORDER BY s) > 0", "= 40", "TRUE");
    }

    @Test
    public void theQualifysPredicateReadsTheValueShown() {
        assertShown("SELECT DRAWN AS s FROM REL QUALIFY " + HALF + " AND COUNT(*) OVER () > 0", "BETWEEN 1 AND 39",
            HALF);
        assertShown("SELECT DRAWN AS s, COUNT(*) OVER () AS n FROM REL QUALIFY " + HALF + " AND n > 0",
            "BETWEEN 1 AND 39", HALF);
        assertShown("SELECT DRAWN AS s, HASH(s) AS n FROM REL QUALIFY MOD(ABS(n), 2) = 0"
            + " AND ROW_NUMBER() OVER (ORDER BY n) > 0", "BETWEEN 1 AND 39", "n = HASH(s) AND " + HALF);
        // The predicate reads another drawn item than the window: neither value is lost.
        assertShown("SELECT DRAWN AS s, UUID_STRING() AS u, RANK() OVER (ORDER BY HASH(s)) AS k FROM REL"
            + " QUALIFY LENGTH(u) = 36", "= 40", "k = r", RANKED);
    }

    @Test
    public void aWindowInTheSelectListReadsTheValueShown() {
        assertShown("SELECT DRAWN AS s, COUNT(*) OVER (PARTITION BY s) AS n FROM REL", "= 40", "n = 1");
        assertShown("SELECT DRAWN AS s, HASH(s) AS n, RANK() OVER (ORDER BY n) AS k FROM REL", "= 40",
            "n = HASH(s) AND k = r", RANKED);
        assertShown("SELECT DRAWN AS s, RANK() OVER (ORDER BY HASH(s)) AS k FROM REL", "= 40", "k = r", RANKED);
        assertShown("SELECT DRAWN AS s, MAX(HASH(s)) OVER () AS k FROM REL", "= 40", "k = r",
            "(SELECT *, MAX(HASH(s)) OVER () AS r FROM (@))");
        // What stands beside a window in its item.
        assertShown("SELECT DRAWN AS s, COUNT(*) OVER () * 0 + HASH(s) AS n FROM REL", "= 40", "n = HASH(s)");
    }

    @Test
    public void everyOtherReaderReadsTheValueShown() {
        assertShown("SELECT DRAWN AS s, HASH(s) AS n FROM REL", "= 40", "n = HASH(s)");
        assertShown("SELECT DRAWN AS s, COUNT(*) AS n FROM REL GROUP BY s", "= 40", "n = 1");
        assertShown("SELECT DRAWN AS s, COUNT(*) AS n FROM REL GROUP BY s HAVING " + HALF, "BETWEEN 1 AND 39", HALF);
        assertShown("SELECT s FROM (SELECT DRAWN AS s FROM REL) QUALIFY " + HALF
            + " AND ROW_NUMBER() OVER (ORDER BY s) > 0", "BETWEEN 1 AND 39", HALF);
        for (int relation = 0; relation < RELATIONS.length - 1; relation++) {
            for (final String drawn : DRAWN) {
                // Over a join the account computes the item again after the WHERE (see WhereAliasValuesTest).
                final String asked = over("SELECT DRAWN AS s FROM REL WHERE " + HALF, drawn, RELATIONS[relation]);
                assertEquals("[[true, true]]", engine.executeQuery("SELECT COUNT(*) BETWEEN 1 AND 39, COUNT(*) ="
                    + " COUNT_IF(" + HALF + ") FROM (" + asked + ")").getRows().toString(), asked);
            }
        }
    }

    @Test
    public void aSortReadsTheValueShown() {
        // The rows' second column rises, by its absolute value.
        for (final String query : new String[] {
                "SELECT DRAWN AS s, HASH(s) AS n FROM REL ORDER BY ABS(n)",
                "SELECT DRAWN AS s, HASH(s) AS n FROM REL ORDER BY 1 + 1, ABS(HASH(s))",
                "SELECT DRAWN AS s, HASH(s) AS n, COUNT(*) OVER () AS c FROM REL ORDER BY 1 + 1, ABS(HASH(s))",
                "SELECT DRAWN AS s, HASH(s) AS n, COUNT(*) OVER () AS c FROM REL"
                    + " ORDER BY ROW_NUMBER() OVER (ORDER BY ABS(HASH(s)))",
                "SELECT DRAWN AS s, HASH(s) AS n FROM REL QUALIFY ROW_NUMBER() OVER (ORDER BY s) > 0"
                    + " ORDER BY 1 + 1, ABS(HASH(s))"}) {
            for (final String[] relation : RELATIONS) {
                for (final String drawn : DRAWN) {
                    final String asked = over(query, drawn, relation);
                    final List<Row> rows = engine.executeQuery(asked).getRows();
                    assertEquals(40, rows.size(), asked);
                    for (int i = 1; i < rows.size(); i++) {
                        assertTrue(size(rows.get(i - 1)).compareTo(size(rows.get(i))) <= 0, asked + " row " + i);
                    }
                }
            }
        }
    }

    private static BigDecimal size(final Row row) {
        return new BigDecimal(row.getValue(1).toString()).abs();
    }

    @Test
    public void theNumbersCountUpOverTheRows() {
        for (final String seq : new String[] {"SEQ1()", "SEQ2()", "SEQ4()", "SEQ8()"}) {
            assertEngineAnswer("0|0 ;; 3|1 ;; 6|2 ;; 9|3", "SELECT id, " + seq + " AS s FROM t WHERE id < 12"
                + " QUALIFY ROW_NUMBER() OVER (ORDER BY s) > 0 ORDER BY id");
            // The rows kept show the numbers the window read, and the predicate tested.
            assertEngineAnswer("6|2 ;; 9|3", "SELECT id, " + seq + " AS s FROM t WHERE id < 12"
                + " QUALIFY ROW_NUMBER() OVER (ORDER BY s DESC) <= 2 ORDER BY id");
            assertEngineAnswer("6|2 ;; 9|3", "SELECT id, " + seq + " AS s FROM t WHERE id < 12"
                + " QUALIFY s >= 2 AND COUNT(*) OVER () > 0 ORDER BY id");
            assertEngineAnswer("9|3 ;; 6|2 ;; 3|1 ;; 0|0", "SELECT id, " + seq + " AS s FROM t WHERE id < 12"
                + " ORDER BY s DESC, ABS(id)");
        }
        // A call the predicate writes itself numbers the rows it filters.
        assertEngineAnswer("0 ;; 3", "SELECT id FROM t QUALIFY SEQ4() < 2 AND COUNT(*) OVER () > 0 ORDER BY id");
    }

    @Test
    public void oneColumnsRowNumberAndAnExpressionsAgree() {
        // A key that is a column is numbered in one pass, any other row by row.
        for (final String key : new String[] {"s", "s + 0"}) {
            assertEngineAnswer("38 ;; 39", "SELECT s FROM (SELECT SEQ4() AS s FROM t)"
                + " QUALIFY ROW_NUMBER() OVER (ORDER BY " + key + " DESC) <= 2 ORDER BY s");
            assertEngineAnswer("38 ;; 39", "SELECT SEQ4() AS s FROM t"
                + " QUALIFY ROW_NUMBER() OVER (ORDER BY " + key + " DESC) <= 2 ORDER BY s");
        }
    }

    @Test
    public void aSequenceIsDrawnInTheOrderOfTheRows() {
        engine.execute("CREATE SEQUENCE sq");
        assertEngineAnswer("0|1 ;; 3|2 ;; 6|3 ;; 9|4", "SELECT id, sq.NEXTVAL AS n FROM t WHERE id < 12"
            + " QUALIFY ROW_NUMBER() OVER (PARTITION BY MOD(id, 2) ORDER BY n) > 0 ORDER BY id");
    }

    @Test
    public void anItemBesideAWindowReadsTheItemsBeforeIt() {
        assertEngineAnswer("1|1-1 ;; 4|4-2", "SELECT id + 1 AS s, s || '-' || ROW_NUMBER() OVER (ORDER BY id) AS n"
            + " FROM t WHERE id < 6 ORDER BY s");
    }
}
