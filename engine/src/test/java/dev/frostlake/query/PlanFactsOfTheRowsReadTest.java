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
 * What a plan takes for settled is told by the rows the relation reads: those of its AT or BEFORE point, those a
 * dynamic table's refresh left, those this transaction sees - never by the ones the table holds now.
 */
public class PlanFactsOfTheRowsReadTest extends MeasuredCellsTestSupport {

    private static final String LOOKUPS = "CREATE TABLE s (k INT, v INT)";

    private void lookups() {
        engine.execute(LOOKUPS);
        engine.execute("INSERT INTO s VALUES (1, 10), (2, 20), (9, 90)");
        engine.execute("CREATE TABLE one (a INT)");
        engine.execute("INSERT INTO one VALUES (1)");
    }

    /** A table of 1 and 2 beside their thousands, named in q, whose rows are then replaced by {@code now}. */
    private void replacedBy(final String now) {
        lookups();
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, 1000), (2, 2000)");
        engine.execute("SET q = LAST_QUERY_ID()");
        engine.execute("CREATE VIEW w AS SELECT * FROM t");
        engine.execute("DELETE FROM t");
        if (now != null) {
            engine.execute("INSERT INTO t VALUES " + now);
        }
    }

    @Test
    public void aCorrelatedSubqueryLooksUpTheKeysOfTheRowsRead() {
        replacedBy(null);
        final String at = "t AT(STATEMENT => $q) a";
        assertCells(new String[][] {
            {"SELECT a.k FROM " + at + " WHERE EXISTS (SELECT 1 FROM s WHERE s.k = a.k) ORDER BY 1", "1 ;; 2"},
            {"SELECT a.k FROM " + at + " WHERE NOT EXISTS (SELECT 1 FROM s WHERE s.k = a.k)", ""},
            {"SELECT a.k, (SELECT SUM(v) FROM s WHERE s.k = a.k) FROM " + at + " ORDER BY 1", "1|10 ;; 2|20"},
            {"SELECT a.k, (SELECT COUNT(*) FROM s WHERE s.k * 1000 = a.v) FROM " + at + " ORDER BY 1", "1|1 ;; 2|1"},
            {"SELECT a.k FROM " + at + " WHERE a.v IN (SELECT s.k * 1000 FROM s WHERE s.k = a.k) ORDER BY 1",
                "1 ;; 2"},
            {"SELECT a.k FROM " + at + " WHERE a.k NOT IN (SELECT s.k FROM s WHERE s.k = a.k)", ""},
            {"WITH c AS (SELECT k j FROM t AT(STATEMENT => $q)) SELECT c.j, (SELECT SUM(v) FROM s WHERE s.k = c.j)"
                + " FROM c ORDER BY 1", "1|10 ;; 2|20"},
            {"SELECT a.k FROM (SELECT * FROM t AT(STATEMENT => $q)) a WHERE EXISTS (SELECT 1 FROM s WHERE s.k = a.k)"
                + " ORDER BY 1", "1 ;; 2"},
            {"SELECT a.k FROM w AT(STATEMENT => $q) a WHERE EXISTS (SELECT 1 FROM s WHERE s.k * 1000 = a.v) ORDER BY 1",
                "1 ;; 2"},
        });
    }

    @Test
    public void aConditionIsSettledByTheVersionRead() {
        replacedBy("(1, -1), (2, -2)");
        assertCells(new String[][] {
            {"SELECT (SELECT SUM(IFF(v > 0, 1, 0)) FROM t AT(STATEMENT => $q))", "2"},
            {"SELECT (SELECT SUM(IFF(v > 0, 1, 0)) FROM t AT(STATEMENT => $q)), (SELECT COUNT(*) FROM t"
                + " AT(STATEMENT => $q))", "2|2"},
            {"SELECT (SELECT SUM(IFF(v > 0, 1, 0)) FROM t), (SELECT SUM(IFF(v > 0, 1, 0)) FROM t AT(STATEMENT => $q))",
                "0|2"},
            {"SELECT (SELECT SUM(IFF(v > 0, 1, 0)) FROM w AT(STATEMENT => $q)), (SELECT COUNT(*) FROM t)", "2|2"},
            {"SELECT a.k, (SELECT MAX(a) FROM one) = 1 AND a.v > 100 FROM t AT(STATEMENT => $q) a, (SELECT COUNT(*)"
                + " FROM t) n ORDER BY 1", "1|true ;; 2|true"},
            {"SELECT a.k FROM t a WHERE (SELECT MAX(a) FROM one) = 1 AND a.v < 0 AND EXISTS (SELECT 1 FROM t"
                + " AT(STATEMENT => $q) b WHERE b.k = a.k) ORDER BY 1", "1 ;; 2"},
        });
        engine.execute("UNSET q");
    }

    @Test
    public void bothReadingsOfOneTableAreTaggedByTheirOwnRows() {
        replacedBy("(1, 7), (2, 8)");
        assertEngineAnswer("NUMBER(38,0)[SB2]|NUMBER(38,0)[SB1]", "SELECT DISTINCT SYSTEM$TYPEOF(a.v), SYSTEM$TYPEOF(b.v)"
            + " FROM t AT(STATEMENT => $q) a JOIN t b ON a.k = b.k");
    }

    @Test
    public void aPointInsideTheTransactionIsReadByItsOwnRows() {
        lookups();
        engine.execute("CREATE TABLE t (k INT, v INT)");
        engine.execute("INSERT INTO t VALUES (1, -1), (2, -2)");
        engine.execute("BEGIN");
        engine.execute("UPDATE t SET v = k * 1000");
        engine.execute("SET q = LAST_QUERY_ID()");
        engine.execute("DELETE FROM t");
        engine.execute("INSERT INTO t VALUES (1, -5)");
        assertCells(new String[][] {
            {"SELECT (SELECT SUM(IFF(v > 0, 1, 0)) FROM t AT(STATEMENT => $q)), (SELECT SUM(IFF(v > 0, 1, 0)) FROM t)",
                "2|0"},
            {"SELECT a.k FROM t AT(STATEMENT => $q) a WHERE EXISTS (SELECT 1 FROM s WHERE s.k * 1000 = a.v) ORDER BY 1",
                "1 ;; 2"},
            {"SELECT k FROM t WHERE (SELECT MAX(a) FROM one) = 1 AND v < 0", "1"},
        });
        engine.execute("COMMIT");
    }

    @Test
    public void aTableOnlyThisTransactionFilledIsNotTakenForEmpty() {
        lookups();
        engine.execute("CREATE TABLE e (k INT)");
        engine.execute("BEGIN");
        engine.execute("INSERT INTO e VALUES (1), (2)");
        // Refused as over the same rows committed.
        assertAnswer(unsupportedAt(13), "SELECT s.k, (SELECT e.k FROM e WHERE e.k < s.k) FROM s");
        engine.execute("COMMIT");
        assertAnswer(unsupportedAt(13), "SELECT s.k, (SELECT e.k FROM e WHERE e.k < s.k) FROM s");
    }

    @Test
    public void aDynamicTableIsReadByTheRowsOfItsRefresh() {
        lookups();
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS facts_wh");
        engine.execute("CREATE TABLE b (k INT, v INT)");
        engine.execute("INSERT INTO b VALUES (1, 1000), (2, 2000)");
        engine.execute("CREATE DYNAMIC TABLE d TARGET_LAG = '1 day' WAREHOUSE = facts_wh AS SELECT k, v FROM b");
        engine.execute("DELETE FROM b");
        engine.execute("INSERT INTO b VALUES (1, -1), (NULL, -2)");
        final String[][] refreshed = {
            {"SELECT k FROM d WHERE (SELECT MAX(a) FROM one) = 1 AND v > 100 ORDER BY 1", "1 ;; 2"},
            {"SELECT k FROM (SELECT * FROM d) WHERE (SELECT MAX(a) FROM one) = 1 AND v > 100 ORDER BY 1", "1 ;; 2"},
            {"SELECT d.k FROM d WHERE EXISTS (SELECT 1 FROM s WHERE s.k * 1000 = d.v) ORDER BY 1", "1 ;; 2"},
            {"SELECT s.k, s.k NOT IN (SELECT k FROM d) FROM s ORDER BY 1", "1|false ;; 2|false ;; 9|true"},
        };
        assertCells(refreshed);
        engine.execute("ALTER DYNAMIC TABLE d REFRESH");
        assertCells(new String[][] {
            {"SELECT k FROM d WHERE (SELECT MAX(a) FROM one) = 1 AND v > 100 ORDER BY 1", ""},
            {"SELECT s.k, s.k NOT IN (SELECT k FROM d) FROM s ORDER BY 1", unsupportedAt(24)},
        });
        engine.execute("DROP WAREHOUSE facts_wh");
    }
}
