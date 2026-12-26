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
 * A row whose QUALIFY predicate cannot be computed refuses the statement, in the sentence the same expression raises
 * in a WHERE or a select list, wherever the fault stands: beside an inline window, in a window's argument, behind a
 * select alias, over grouped rows, in a derived table. A fault the predicate does not read raises nothing.
 */
public class QualifyRowFaultTest extends BaseDatabaseTest {

    private static final String NOT_NUMERIC = "Numeric value 'x' is not recognized";

    private static final String ZERO = "Division by zero";

    @BeforeEach
    public void createRows() {
        engine.execute("CREATE OR REPLACE TABLE e (d VARCHAR, n INT)");
        engine.execute("INSERT INTO e VALUES ('1', 1), ('1', 2), ('x', 0), ('y', 3)");
        engine.execute("CREATE OR REPLACE TABLE o (k INT, w INT)");
        engine.execute("INSERT INTO o VALUES (0, 5), (1, 6)");
    }

    /** Every row joined with " | ", "no row", or the refusal. */
    private String answer(final String sql) {
        try {
            final StringBuilder rows = new StringBuilder();
            for (final Row row : engine.executeQuery(sql).getRows()) {
                rows.append(rows.length() > 0 ? " | " : "").append(row.getValues());
            }
            return rows.length() > 0 ? rows.toString() : "no row";
        } catch (final RuntimeException refused) {
            return String.valueOf(refused.getMessage());
        }
    }

    @Test
    public void aFailingCastIsRaisedAsAWhereRaisesIt() {
        assertEquals(NOT_NUMERIC, answer("SELECT d FROM e WHERE d::INT > 0"));
        assertEquals(NOT_NUMERIC, answer("SELECT d::INT FROM e"));
        assertEquals(NOT_NUMERIC, answer("SELECT d FROM e QUALIFY COUNT(*) OVER (PARTITION BY d) > d::INT"));
        assertEquals(NOT_NUMERIC, answer("SELECT d, COUNT(*) OVER (PARTITION BY d) c FROM e QUALIFY c > d::INT"));
    }

    @Test
    public void aDivisionByZeroIsRaised() {
        assertEquals(ZERO, answer("SELECT n FROM e WHERE 1 / n > 0"));
        assertEquals(ZERO, answer("SELECT n FROM e QUALIFY ROW_NUMBER() OVER (ORDER BY n) > 1 / n"));
        assertEquals(ZERO, answer("SELECT n, ROW_NUMBER() OVER (ORDER BY n) r FROM e QUALIFY r / n > 0"));
    }

    @Test
    public void aWindowsOwnArgumentIsRaised() {
        assertEquals(NOT_NUMERIC, answer("SELECT n FROM e QUALIFY SUM(d::INT) OVER (ORDER BY n) > 0"));
        assertEquals(ZERO, answer("SELECT n FROM e QUALIFY ROW_NUMBER() OVER (ORDER BY 1 / n) > 0"));
    }

    @Test
    public void aSelectAliasRaisesItsFaultWhereThePredicateReadsIt() {
        assertEquals(NOT_NUMERIC,
            answer("SELECT d::INT AS v FROM e QUALIFY v > 0 AND ROW_NUMBER() OVER (ORDER BY n) > 0"));
        assertEquals(ZERO,
            answer("SELECT 10 / n AS v, v + 1 AS w FROM e QUALIFY w > 0 AND ROW_NUMBER() OVER (ORDER BY n) > 0"));
        // The first row by n is the one that faults: a predicate that does not read the alias drops it unread.
        assertEquals("[10.000000] | [5.000000] | [3.333333]",
            answer("SELECT 10 / n AS v FROM e QUALIFY ROW_NUMBER() OVER (ORDER BY n) > 1 ORDER BY n"));
    }

    @Test
    public void anAliasOverAnotherAliasFiltersByItsValue() {
        assertEquals("[1, 2, 1] | [2, 3, 2]",
            answer("SELECT n AS a, a + 1 AS b, ROW_NUMBER() OVER (ORDER BY n) - 1 AS r FROM e"
                + " QUALIFY b IN (2, 3) ORDER BY n"));
        assertEquals("[1, 2, 3]",
            answer("SELECT n AS a, ROW_NUMBER() OVER (ORDER BY n) AS r, r + 1 AS q FROM e QUALIFY q = 3"));
    }

    @Test
    public void anOperandThatDecidesThePredicateLeavesTheOthersFaultUnread() {
        assertEquals("[1] | [2] | [3]",
            answer("SELECT n FROM e QUALIFY ROW_NUMBER() OVER (ORDER BY n) > 1 AND 1 / n > 0 ORDER BY n"));
        assertEquals("[0] | [1] | [2] | [3]",
            answer("SELECT n FROM e QUALIFY COUNT(*) OVER () = 4 OR 1 / n > 0 ORDER BY n"));
        assertEquals("[1] | [2] | [3]",
            answer("SELECT n FROM e QUALIFY IFF(ROW_NUMBER() OVER (ORDER BY n) = 1, FALSE, 1 / n > 0) ORDER BY n"));
    }

    @Test
    public void groupedRowsAndJoinsRaiseTheirFaults() {
        assertEquals(NOT_NUMERIC,
            answer("SELECT d, COUNT(*) FROM e GROUP BY d QUALIFY ROW_NUMBER() OVER (ORDER BY d) > d::INT"));
        assertEquals(ZERO,
            answer("SELECT d, SUM(n) s FROM e GROUP BY d QUALIFY RANK() OVER (ORDER BY d) > 1 / s"));
        assertEquals(ZERO,
            answer("SELECT e.n, o.w FROM e JOIN o ON o.k = e.n QUALIFY COUNT(*) OVER () > o.w / o.k"));
        assertEquals(NOT_NUMERIC,
            answer("SELECT o.w FROM e JOIN o ON o.k = e.n QUALIFY COUNT(*) OVER () > e.d::INT AND TRUE ORDER BY 1"));
    }

    @Test
    public void aDerivedRelationsFaultIsRaisedWhenThePredicateReadsIt() {
        assertEquals(NOT_NUMERIC, answer("SELECT n FROM (SELECT d::INT AS v, n FROM e)"
            + " QUALIFY ROW_NUMBER() OVER (ORDER BY n) > v"));
        assertEquals("[1] | [2]", answer("SELECT n FROM (SELECT d::INT AS v, n FROM e)"
            + " QUALIFY ROW_NUMBER() OVER (ORDER BY n) IN (2, 3) ORDER BY n"));
        assertEquals(NOT_NUMERIC, answer("SELECT * FROM (SELECT d FROM e"
            + " QUALIFY COUNT(*) OVER (PARTITION BY d) > d::INT)"));
        assertEquals(NOT_NUMERIC, answer("WITH c AS (SELECT d FROM e"
            + " QUALIFY COUNT(*) OVER (PARTITION BY d) > d::INT) SELECT COUNT(*) FROM c"));
    }

    @Test
    public void aWriteOverAFaultingQualifyWritesNothing() {
        engine.execute("CREATE OR REPLACE TABLE sink (d VARCHAR)");
        assertEquals(NOT_NUMERIC, answer("INSERT INTO sink SELECT d FROM e"
            + " QUALIFY COUNT(*) OVER (PARTITION BY d) > d::INT"));
        assertEquals("[0]", answer("SELECT COUNT(*) FROM sink"));
    }

    @Test
    public void aCorrelatedQualifyRaisesAndFilters() {
        assertEquals("[1]", answer("SELECT k FROM o WHERE EXISTS (SELECT n + o.k AS z FROM e WHERE n = 1"
            + " QUALIFY z = 2 AND ROW_NUMBER() OVER (ORDER BY n) = 1) ORDER BY k"));
    }
}
