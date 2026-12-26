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

import dev.frostlake.AnyCorrelatedSubqueries;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A correlated EXISTS standing as a value is computed for each outer row wherever it stands: in the first condition of
 * a searched CASE, in a conditional's other places, under an OR or an AND, in a select list, a SET value and a DML
 * WHERE alike, and over a derived set operation carrying the outer row. The cells asserted as the engine's answer are
 * its own; every other cell is live-verified.
 */
@AnyCorrelatedSubqueries
public class ExistsValueJudgementEdgesTest extends MeasuredCellsTestSupport {

    private static final String NULL_KEY = "EXISTS (SELECT 1 FROM i WHERE tm.k IS NULL)";

    @BeforeEach
    public void createTables() {
        engine.execute("CREATE OR REPLACE TABLE i (k INT, v INT)");
        engine.execute("INSERT INTO i VALUES (1, 10), (NULL, 20)");
        engine.execute("CREATE OR REPLACE TABLE tm (k INT, a INT, b BOOLEAN, s VARCHAR)");
        engine.execute("INSERT INTO tm VALUES (1, 1, TRUE, 'x'), (NULL, 1, FALSE, 'y'), (2, 1, NULL, 'z')");
    }

    @Test
    public void anOrSettledTrueLeavesItsExistsUnjudged() {
        assertAnswer("true ;; true ;; true", "SELECT a = 1 OR " + NULL_KEY + " FROM tm");
        engine.execute("UPDATE tm SET b = a = 1 OR " + NULL_KEY);
        assertAnswer("1|true ;; 2|true ;; null|true", "SELECT k, b FROM tm ORDER BY k");
        engine.execute("UPDATE tm SET b = FALSE");
        engine.execute("MERGE INTO tm USING (SELECT 1 q) src ON tm.a = src.q WHEN MATCHED THEN UPDATE SET b = a = 1 OR "
            + NULL_KEY);
        assertAnswer("1|true ;; 2|true ;; null|true", "SELECT k, b FROM tm ORDER BY k");
    }

    @Test
    public void aSearchedCasesFirstConditionIsJudged() {
        assertEngineAnswer("null ;; true ;; null", "SELECT CASE WHEN " + NULL_KEY + " THEN TRUE END FROM tm");
        assertEngineAnswer("3|0", "UPDATE tm SET b = CASE WHEN " + NULL_KEY + " THEN TRUE END");
        assertEngineAnswer("1|0", "UPDATE tm SET a = 1 WHERE CASE WHEN " + NULL_KEY + " THEN TRUE END");
        assertEngineAnswer("3", "MERGE INTO tm USING (SELECT 1 q) src ON tm.a = src.q WHEN MATCHED THEN "
            + "UPDATE SET b = CASE WHEN " + NULL_KEY + " THEN TRUE END");
        assertEquals("OK", answerOk("UPDATE tm SET a = 1 WHERE a = 1 OR " + NULL_KEY));
    }

    @Test
    public void whatAConditionalReadsFirstIsJudged() {
        engine.execute("UPDATE tm SET a = 2 WHERE k = 1");
        engine.execute("UPDATE tm SET a = 3 WHERE k IS NULL");
        engine.execute("UPDATE tm SET a = 5 WHERE k = 2");
        assertEngineAnswer("2|null ;; 3|true ;; 5|null", "SELECT a, CASE WHEN " + NULL_KEY + " THEN TRUE END FROM tm ORDER BY a");
        assertEngineAnswer("2|0 ;; 3|1 ;; 5|0", "SELECT a, IFF(" + NULL_KEY + ", 1, 0) FROM tm ORDER BY a");
        assertEngineAnswer("2|null ;; 3|1 ;; 5|null", "SELECT a, CASE " + NULL_KEY + " WHEN TRUE THEN 1 END FROM tm ORDER BY a");
        assertEngineAnswer("2|null ;; 3|1 ;; 5|null",
            "SELECT a, CASE WHEN a > 9 THEN 0 WHEN " + NULL_KEY + " THEN 1 END FROM tm ORDER BY a");
        assertEngineAnswer("3",
            "SELECT a FROM tm WHERE CASE WHEN " + NULL_KEY + " THEN TRUE END ORDER BY a");
        assertAnswer("2|null ;; 3|null ;; 5|null",
            "SELECT a, CASE WHEN a = 1 THEN " + NULL_KEY + " END FROM tm ORDER BY a");
    }

    @Test
    public void anOrOrAnAndTheStatisticsDoNotSettleIsJudged() {
        engine.execute("UPDATE tm SET a = 2 WHERE k = 1");
        engine.execute("UPDATE tm SET a = 3 WHERE k IS NULL");
        engine.execute("UPDATE tm SET a = 5 WHERE k = 2");
        assertEngineAnswer("false ;; true ;; false", "SELECT a = 1 OR " + NULL_KEY + " FROM tm ORDER BY a");
        assertAnswer("2|true ;; 3|true ;; 5|true", "SELECT a, a > 1 OR " + NULL_KEY + " FROM tm ORDER BY a");
        assertAnswer("false ;; false ;; false", "SELECT a = 1 AND " + NULL_KEY + " FROM tm ORDER BY a");
        assertAnswer("true ;; true ;; true", "SELECT TRUE OR " + NULL_KEY + " FROM tm ORDER BY a");
        assertEngineAnswer("false ;; true ;; false", "SELECT FALSE OR " + NULL_KEY + " FROM tm ORDER BY a");
    }

    @Test
    public void aDerivedUnionCarryingTheOuterRowIsAnsweredWhereFiltered() {
        engine.execute("CREATE OR REPLACE TABLE t (id VARCHAR, n INT)");
        engine.execute("INSERT INTO t SELECT 'p1', 2 UNION ALL SELECT 'p2', 3 UNION ALL SELECT 'p3', NULL");
        assertEngineAnswer("p1|true ;; p2|true ;; p3|true",
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v UNION ALL SELECT 5) d WHERE d.v > 2) FROM t x ORDER BY 1");
        assertEngineAnswer("p1|true ;; p2|true ;; p3|true",
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT 5 v UNION ALL SELECT x.n) d WHERE d.v > 2) FROM t x ORDER BY 1");
        assertEngineAnswer("p1|false ;; p2|false ;; p3|false", "SELECT x.id, NOT EXISTS (SELECT 1 FROM (SELECT x.n v UNION ALL SELECT 5) d "
            + "WHERE d.v > 2) FROM t x ORDER BY 1");
        assertEngineAnswer("p1 ;; p2 ;; p3", "SELECT x.id FROM t x WHERE EXISTS (SELECT 1 FROM (SELECT x.n v UNION ALL "
            + "SELECT 5) d WHERE d.v > 2) ORDER BY 1");
        assertAnswer("p1|true ;; p2|true ;; p3|true",
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v UNION ALL SELECT 5) d) FROM t x ORDER BY 1");
        assertAnswer("p1|false ;; p2|true ;; p3|null",
            "SELECT x.id, EXISTS (SELECT 1 FROM (SELECT x.n v) d WHERE d.v > 2) FROM t x ORDER BY 1");
    }

    /** "OK" where a statement runs, else its refusal. */
    private String answerOk(final String sql) {
        final String answered = answer(sql);
        return answered.startsWith("REFUSED") ? answered : "OK";
    }
}
