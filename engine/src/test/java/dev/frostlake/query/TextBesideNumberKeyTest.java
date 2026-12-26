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

import dev.frostlake.executor.operators.JoinOperator;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A text key beside a number key is compared as the number it spells, in a correlated subquery, a membership and a
 * join over computed keys: several spellings of a number are one key, and a text that spells none refuses the
 * statement by the row the comparison meets, a row a filter dropped before it aside.
 */
public class TextBesideNumberKeyTest extends MeasuredCellsTestSupport {

    private static final String REFUSED_X = "REFUSED Numeric value 'x' is not recognized";

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE n(id INT, k NUMBER(10,1))");
        engine.execute("INSERT INTO n VALUES (1, 1), (2, 2), (3, 2.5), (4, 4), (5, NULL)");
        engine.execute("CREATE TABLE t(id INT, k VARCHAR)");
        engine.execute("INSERT INTO t VALUES (10, '1'), (11, ' 02 '), (12, '2.50'), (13, NULL), (14, '7')");
        engine.execute("CREATE TABLE twice(id INT, k VARCHAR)");
        engine.execute("INSERT INTO twice VALUES (20, '1'), (21, '01'), (22, '1.0'), (23, '2')");
        engine.execute("CREATE TABLE odd(id INT, k VARCHAR)");
        engine.execute("INSERT INTO odd VALUES (30, '1'), (31, 'x'), (32, '2')");
    }

    @Test
    public void aCorrelatedSubqueryMeetsEverySpelling() {
        assertEquals("1 ;; 2 ;; 3",
            answer("SELECT id FROM n WHERE EXISTS (SELECT 1 FROM t WHERE t.k = n.k) ORDER BY id"));
        assertEquals("4 ;; 5",
            answer("SELECT id FROM n WHERE NOT EXISTS (SELECT 1 FROM t WHERE t.k = n.k) ORDER BY id"));
        assertEquals("10 ;; 11 ;; 12",
            answer("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM n WHERE t.k = n.k) ORDER BY id"));
        assertEquals("1|10 ;; 2|11 ;; 3|12 ;; 4|null ;; 5|null",
            answer("SELECT id, (SELECT MAX(t.id) FROM t WHERE t.k = n.k) FROM n ORDER BY id"));
        assertEquals("10|1 ;; 11|2 ;; 12|3 ;; 13|null ;; 14|null",
            answer("SELECT id, (SELECT MAX(n.id) FROM n WHERE t.k = n.k) FROM t ORDER BY id"));
    }

    @Test
    public void anAggregateTakesEverySpellingOfOneNumber() {
        assertEquals("1|3|22 ;; 2|1|23 ;; 3|0|null ;; 4|0|null ;; 5|0|null",
            answer("""
                SELECT id, (SELECT COUNT(*) FROM twice t WHERE t.k = n.k), (SELECT MAX(t.id) FROM twice t WHERE t.k = n.k)
                FROM n ORDER BY id"""));
    }

    @Test
    public void aMembershipMeetsEverySpelling() {
        assertEquals("1|true ;; 2|true ;; 3|true ;; 4|null ;; 5|null",
            answer("SELECT id, k IN (SELECT k FROM t) FROM n ORDER BY id"));
        assertEquals("10 ;; 11 ;; 12", answer("SELECT id FROM t WHERE k IN (SELECT k FROM n) ORDER BY id"));
        assertEquals("14", answer("SELECT id FROM t WHERE k NOT IN (SELECT k FROM n WHERE k IS NOT NULL) ORDER BY id"));
    }

    @Test
    public void aTextThatSpellsNoNumberRefusesTheStatement() {
        assertEquals(REFUSED_X, answer("SELECT id FROM n WHERE EXISTS (SELECT 1 FROM odd WHERE odd.k = n.k) ORDER BY id"));
        assertEquals(REFUSED_X, answer("SELECT id FROM odd WHERE EXISTS (SELECT 1 FROM n WHERE odd.k = n.k) ORDER BY id"));
        assertEquals(REFUSED_X, answer("SELECT id FROM n WHERE k IN (SELECT k FROM odd) ORDER BY id"));
        assertEquals(REFUSED_X, answer("SELECT n.id FROM n JOIN odd ON TRIM(odd.k) = n.k ORDER BY 1"));
    }

    @Test
    public void aRowAFilterDroppedIsNotJudged() {
        assertEquals("1 ;; 2",
            answer("SELECT id FROM n WHERE EXISTS (SELECT 1 FROM odd WHERE odd.id <> 31 AND odd.k = n.k) ORDER BY id"));
        assertEquals("1 ;; 2", answer("SELECT id FROM n WHERE k IN (SELECT k FROM odd WHERE id <> 31) ORDER BY id"));
        assertEquals("30 ;; 32",
            answer("SELECT id FROM odd WHERE id <> 31 AND k IN (SELECT k FROM n WHERE k IS NOT NULL) ORDER BY id"));
    }

    @Test
    public void aStringOfAVariantIsNoNumber() {
        engine.execute("CREATE TABLE v(id INT, k VARIANT)");
        engine.execute("INSERT INTO v SELECT 40, TO_VARIANT('1') UNION ALL SELECT 41, TO_VARIANT(2)");
        assertEquals("2", answer("SELECT id FROM n WHERE EXISTS (SELECT 1 FROM v WHERE v.k = n.k) ORDER BY id"));
    }

    @Test
    public void aJoinOverComputedKeysComparesTheRowsOfOneKeyAlone() {
        assertComparing(3, "1|10 ;; 2|11 ;; 3|12", "SELECT n.id, t.id FROM n JOIN t ON TRIM(t.k) = n.k ORDER BY 1");
        assertComparing(3, "1|10 ;; 2|11 ;; 3|12", "SELECT n.id, t.id FROM n JOIN t ON n.k + 0 = t.k ORDER BY 1");
    }

    /** Asserts a statement's answer and, on the embedded engine, how many pairs of rows that hold a key it compared. */
    private void assertComparing(final long pairs, final String expected, final String sql) {
        final long before = JoinOperator.pairsCompared();
        assertEquals(expected, answer(sql), sql);
        if (!sessionLivesElsewhere()) {
            // The row of a NULL key on each side makes one more.
            assertEquals(pairs + 1, JoinOperator.pairsCompared() - before, sql);
        }
    }
}
