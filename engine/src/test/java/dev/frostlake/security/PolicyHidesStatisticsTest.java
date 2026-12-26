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

package dev.frostlake.security;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * No plan rests on what a policy keeps from the reader: a table behind a masking or a row access policy answers as one
 * holding the rows the reader is handed does, and two tables that differ only in what a policy withholds are told
 * apart by nothing - no answer, no refusal, no storage tag and no plan.
 */
public class PolicyHidesStatisticsTest extends MeasuredCellsTestSupport {

    private static final String COLUMNS = " (k INT, v INT, s VARCHAR, d DATE, n INT, u INT)";

    /** What every reader is handed. */
    private static final String SEEN =
        "SELECT column1, column1 * 1000, 'm' || column1, '2026-01-01'::DATE + column1, 5, NULL FROM VALUES (1), (2), (3)";

    /** The rows stored behind the masks, their keys the ones seen. */
    private static final String[] STORED = {
        "SELECT column1, -column1, 'a', '1999-01-01'::DATE, IFF(column1 = 1, NULL, column1), 7 FROM VALUES (1), (2), (3)",
        "SELECT column1, column1 * 100000, 'zz', '2990-01-01'::DATE, 0, NULLIF(column1, 1) FROM VALUES (1), (2), (3)"};

    /** The rows a row access policy withholds beside the ones seen. */
    private static final String[] WITHHELD = {
        "SELECT 100 + SEQ4(), -7, 'a', '1999-01-01'::DATE, NULL, 7 FROM TABLE(GENERATOR(ROWCOUNT => 300))",
        "SELECT 101, 99999999, 'zzz', '2990-01-01'::DATE, 0, -7"};

    /** Queries of a relation {@code R}, their answers the same over the rows seen. */
    private static final String[][] ANSWERS = {
        {"SELECT k FROM R x WHERE (SELECT MAX(a) FROM one) = 1 AND v > 100 ORDER BY 1", "1 ;; 2 ;; 3"},
        {"SELECT k FROM R x WHERE (SELECT MAX(a) FROM one) = 2 OR v < 5000 ORDER BY 1", "1 ;; 2 ;; 3"},
        {"SELECT k, (SELECT MAX(a) FROM one) = 1 AND YEAR(d) = 2026, (SELECT MAX(a) FROM one) = 2 OR u IS NULL FROM R x"
            + " ORDER BY 1", "1|true|true ;; 2|true|true ;; 3|true|true"},
        {"SELECT (SELECT SUM(IFF(v > 0, 1, 0)) FROM R x), (SELECT SUM(IFF(v > 10000, 1, 0)) FROM R x)", "3|0"},
        {"SELECT (SELECT COUNT_IF(v < 100) FROM R x), (SELECT SUM(IFF(s > 'b' AND s < 'y', 1, 0)) FROM R x)", "0|3"},
        {"SELECT (SELECT SUM(IFF(n IS NULL, 1, 0)) FROM R x), (SELECT SUM(IFF(u IS NULL, 1, 0)) FROM R x)", "0|3"},
        {"SELECT k FROM R x WHERE v = 1000 AND EXISTS (SELECT 1 FROM one WHERE one.a = x.k)", "1"},
        {"SELECT x.k FROM R x WHERE x.v IN (SELECT l.k * 1000 FROM l WHERE l.k = x.k) ORDER BY 1", "1 ;; 2"},
        {"SELECT x.k, (SELECT SUM(l.w) FROM l WHERE l.k * 1000 = x.v) FROM R x ORDER BY 1", "1|10 ;; 2|20 ;; 3|null"},
        {"SELECT l.k, l.k NOT IN (SELECT n FROM R x) FROM l ORDER BY 1", "1|true ;; 2|true ;; 9|true"},
        {"SELECT l.k FROM l WHERE (l.k, NULL) NOT IN (SELECT k, u FROM R x)", ""},
        {"SELECT k FROM (SELECT * FROM R) x WHERE (SELECT MAX(a) FROM one) = 1 AND v > 100 ORDER BY 1", "1 ;; 2 ;; 3"},
        {"SELECT v::BOOLEAN, n::BOOLEAN FROM R x", "true|true ;; true|true ;; true|true"},
        {"SELECT MAX(v), MIN(d), COUNT(*), COUNT(n), COUNT(u) FROM R x", "3000|2026-01-02|3|3|0"},
    };

    /** Queries of a relation {@code R} whose answer, refusal, tag or plan could tell of the rows withheld. */
    private static final String[] TELLING = {
        "SELECT DISTINCT SYSTEM$TYPEOF(k), SYSTEM$TYPEOF(v), SYSTEM$TYPEOF(n), SYSTEM$TYPEOF(u), SYSTEM$TYPEOF(d) FROM R x",
        "SELECT DISTINCT SYSTEM$TYPEOF(v + 1), SYSTEM$TYPEOF(ABS(v)), SYSTEM$TYPEOF(NVL(u, 1)), SYSTEM$TYPEOF(YEAR(d)),"
            + " SYSTEM$TYPEOF(IFF(v > 0, 1, 100000)), SYSTEM$TYPEOF(DATEDIFF(day, d, '2026-01-01'::DATE)) FROM R x",
        "SELECT SYSTEM$TYPEOF(MAX(v)), SYSTEM$TYPEOF(SUM(v)), SYSTEM$TYPEOF(COUNT(*)), SYSTEM$TYPEOF(COUNT(n)) FROM R x",
        "SELECT SYSTEM$TYPEOF((SELECT MAX(v) FROM R x)), SYSTEM$TYPEOF((SELECT COUNT(*) FROM R x WHERE v > 0))",
        "SELECT (SELECT COUNT(*) + MAX(x.v) FROM one) FROM R x",
        "SELECT (SELECT MAX(z) FROM (SELECT MAX(x.v) z FROM l)) FROM R x",
        "SELECT (SELECT SUM(z) FROM (SELECT COUNT(x.n) z FROM l)) FROM R x",
        "SELECT x.k, (SELECT MAX(CASE WHEN x.v = 1000 THEN 1 WHEN x.v > 5000 THEN 2 ELSE 3 END) FROM l) FROM R x",
        "SELECT x.k, (SELECT l.w FROM l WHERE l.k + x.v > 0) FROM R x",
        "SELECT (k, 2) NOT IN (SELECT v, n FROM R x) FROM l",
        "SELECT l.k, l.k NOT IN (SELECT u FROM R x) FROM l",
        "SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => (SELECT COUNT(*) FROM R y)))",
        "SELECT x.k, g.c FROM R x, LATERAL (SELECT COUNT(*) c FROM TABLE(GENERATOR(ROWCOUNT => x.n))) g",
        "SELECT 1 / (v - 1000) FROM R x WHERE v > 1000 ORDER BY 1",
        "EXPLAIN USING TEXT SELECT k FROM R x WHERE v > 100 AND k > 0",
        "EXPLAIN USING TEXT SELECT k FROM R x WHERE v < 100 OR s < 'b'",
        "EXPLAIN USING TEXT SELECT MAX(v), COUNT(*) FROM R x",
        "EXPLAIN USING TEXT SELECT v FROM R x UNION ALL SELECT k FROM l",
        "EXPLAIN USING TEXT SELECT l.k, (SELECT SUM(IFF(x.v > 0, 1, 0)) FROM R x WHERE x.k = l.k) FROM l",
        "EXPLAIN USING TEXT SELECT COUNT(*) FROM TABLE(GENERATOR(ROWCOUNT => (SELECT MAX(v) FROM R y)))",
        "EXPLAIN USING TEXT SELECT NVL(u, 1), COALESCE(n, 5), IFF(v > 0, 1, 2) FROM R x",
    };

    @BeforeEach
    public void seed() {
        engine.execute("CREATE TABLE one (a INT)");
        engine.execute("INSERT INTO one VALUES (1)");
        engine.execute("CREATE TABLE l (k INT, w INT)");
        engine.execute("INSERT INTO l VALUES (1, 10), (2, 20), (9, 90)");
        engine.execute("CREATE MASKING POLICY m_v AS (x INT, k INT) RETURNS INT -> k * 1000");
        engine.execute("CREATE MASKING POLICY m_s AS (x VARCHAR, k INT) RETURNS VARCHAR -> 'm' || k");
        engine.execute("CREATE MASKING POLICY m_d AS (x DATE, k INT) RETURNS DATE -> '2026-01-01'::DATE + k");
        engine.execute("CREATE MASKING POLICY m_n AS (x INT) RETURNS INT -> 5");
        engine.execute("CREATE MASKING POLICY m_u AS (x INT) RETURNS INT -> NULL");
        engine.execute("CREATE ROW ACCESS POLICY r_k AS (k INT) RETURNS BOOLEAN -> k < 100");
    }

    private void mask(final String kind, final String name) {
        final String[][] masks = {{"v", "m_v USING (v, k)"}, {"s", "m_s USING (s, k)"}, {"d", "m_d USING (d, k)"},
            {"n", "m_n"}, {"u", "m_u"}};
        for (final String[] mask : masks) {
            engine.execute("ALTER " + kind + " " + name + " MODIFY COLUMN " + mask[0] + " SET MASKING POLICY " + mask[1]);
        }
    }

    /** The answers of a relation, each beside its query; the relations are named R alike. */
    private List<String> told(final String relation) {
        final List<String> told = new ArrayList<>();
        for (final String query : TELLING) {
            told.add(query + " => " + answer(query.replace(" R", " " + relation)).replaceAll("\\b[TW]_[01]\\b", "R"));
        }
        return told;
    }

    /**
     * Two relations handing out {@link #SEEN}, differing only in what is kept from the reader.
     */
    private void assertTellsNothing(final String first, final String second) {
        for (final String relation : new String[] {first, second}) {
            for (final String[] query : ANSWERS) {
                assertAnswer(query[1], query[0].replace(" R", " " + relation));
            }
        }
        final List<String> one = told(first);
        final List<String> other = told(second);
        for (int i = 0; i < one.size(); i++) {
            assertEquals(one.get(i), other.get(i));
        }
    }

    private void stored(final String name, final String rows) {
        engine.execute("CREATE TABLE " + name + COLUMNS);
        engine.execute("INSERT INTO " + name + " " + rows);
    }

    @Test
    public void theAnswersAreThoseOfTheRowsSeen() {
        stored("T_0", SEEN);
        stored("T_1", SEEN);
        assertTellsNothing("T_0", "T_1");
    }

    @Test
    public void maskedColumnsTellNothingOfTheirValues() {
        for (int i = 0; i < 2; i++) {
            stored("T_" + i, STORED[i]);
            mask("TABLE", "T_" + i);
            engine.execute("CREATE VIEW W_" + i + " AS SELECT * FROM T_" + i);
        }
        assertTellsNothing("T_0", "T_1");
        assertTellsNothing("W_0", "W_1");
    }

    @Test
    public void aViewsOwnMasksTellNothingOfTheTableBeneath() {
        for (int i = 0; i < 2; i++) {
            stored("T_" + i, STORED[i]);
            engine.execute("CREATE VIEW W_" + i + " AS SELECT * FROM T_" + i);
            mask("VIEW", "W_" + i);
        }
        assertTellsNothing("W_0", "W_1");
    }

    @Test
    public void aMaskGivenByATagTellsNothing() {
        engine.execute("CREATE MASKING POLICY m_i AS (n INT, k INT) RETURNS INT -> k * 1000");
        engine.execute("CREATE TAG hidden");
        engine.execute("ALTER TAG hidden SET MASKING POLICY m_i");
        for (int i = 0; i < 2; i++) {
            stored("T_" + i, STORED[i]);
            mask("TABLE", "T_" + i);
            engine.execute("ALTER TABLE T_" + i + " MODIFY COLUMN v UNSET MASKING POLICY");
            engine.execute("ALTER TABLE T_" + i + " MODIFY COLUMN v SET TAG hidden = 'x'");
        }
        assertTellsNothing("T_0", "T_1");
    }

    @Test
    public void rowsWithheldTellNothing() {
        for (int i = 0; i < 2; i++) {
            stored("T_" + i, SEEN);
            engine.execute("INSERT INTO T_" + i + " " + WITHHELD[i]);
            engine.execute("CREATE VIEW W_" + i + " AS SELECT * FROM T_" + i);
            engine.execute("ALTER VIEW W_" + i + " ADD ROW ACCESS POLICY r_k ON (k)");
        }
        assertTellsNothing("W_0", "W_1");
        for (int i = 0; i < 2; i++) {
            engine.execute("ALTER TABLE T_" + i + " ADD ROW ACCESS POLICY r_k ON (k)");
        }
        assertTellsNothing("T_0", "T_1");
    }

    @Test
    public void aVersionReadThroughAMaskTellsNothing() {
        for (int i = 0; i < 2; i++) {
            stored("T_" + i, STORED[i]);
            engine.execute("SET q_" + i + " = LAST_QUERY_ID()");
            engine.execute("DELETE FROM T_" + i);
            mask("TABLE", "T_" + i);
            engine.execute("CREATE VIEW W_" + i + " AS SELECT * FROM T_" + i + " AT(STATEMENT => $q_" + i + ")");
        }
        assertTellsNothing("W_0", "W_1");
    }
}
