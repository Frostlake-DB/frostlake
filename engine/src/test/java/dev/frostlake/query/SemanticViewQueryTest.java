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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SEMANTIC_VIEW( … ) in a FROM clause: metrics by dimensions of related tables, facts, the condition applied before
 * the metrics, and what the clause refuses.
 */
public class SemanticViewQueryTest extends MeasuredCellsTestSupport {

    private static final String REFUSED = "REFUSED SQL compilation error: | ";

    @BeforeEach
    public void sales() {
        engine.execute("CREATE OR REPLACE TABLE c (cid INT, region VARCHAR, active BOOLEAN)");
        engine.execute("CREATE OR REPLACE TABLE o (oid INT, cid INT, amount NUMBER(10,2), d DATE)");
        engine.execute("CREATE OR REPLACE TABLE r (rid INT, cid INT, days INT)");
        engine.execute("INSERT INTO c VALUES (1, 'EU', true), (2, 'US', true), (3, 'EU', false), (4, NULL, true)");
        engine.execute("INSERT INTO o VALUES (10, 1, 5, '2024-01-01'), (11, 1, 7, '2024-02-01'),"
            + " (12, 2, 3, '2024-01-05'), (13, 9, 1, '2024-01-06'), (14, 4, 2, '2024-01-07')");
        engine.execute("INSERT INTO r VALUES (1, 1, 4), (2, 3, 9)");
        engine.execute("CREATE OR REPLACE SEMANTIC VIEW sales TABLES (cust AS c PRIMARY KEY (cid),"
            + " ord AS o PRIMARY KEY (oid), r PRIMARY KEY (rid))"
            + " RELATIONSHIPS (ord(cid) REFERENCES cust, r(cid) REFERENCES cust)"
            + " FACTS (ord.dbl AS amount * 2, PRIVATE ord.secret AS amount)"
            + " DIMENSIONS (cust.region AS LOWER(region), ord.mon AS MONTH(d), cust.act AS active)"
            + " METRICS (cust.n AS COUNT(cid), ord.total AS SUM(ord.dbl), ord.cnt AS COUNT(*), r.dsum AS SUM(days),"
            + " PRIVATE ord.pm AS MAX(amount), ord.each AS ord.total / ord.cnt, ratio AS ord.total / cust.n)");
    }

    private static String over(final String clauses) {
        return "SELECT * FROM SEMANTIC_VIEW(sales " + clauses + ")";
    }

    @Test
    public void metricsAreGroupedByDimensionsInTheClausesOrder() {
        assertEngineAnswer("2|eu ;; 1|us ;; 1|null", over("METRICS cust.n DIMENSIONS cust.region") + " ORDER BY 2");
        assertEngineAnswer("eu|24.00|2|12.00000000 ;; us|6.00|1|6.00000000 ;; null|6.00|2|3.00000000",
            over("DIMENSIONS region METRICS ord.total, ord.cnt c2, each AS e") + " ORDER BY region");
        assertEngineAnswer("EU|25.00 ;; US|7.00 ;; null|7.00",
            over("DIMENSIONS UPPER(cust.region) AS u METRICS SUM(ord.dbl) + 1 AS s") + " ORDER BY u");
        assertEngineAnswer("36.00", over("METRICS total"));
    }

    @Test
    public void metricsOfSeveralTablesAreAggregatedApart() {
        assertEngineAnswer("eu|24.00|13|2|12.00000000 ;; us|6.00|null|1|6.00000000 ;; null|6.00|null|1|6.00000000",
            over("DIMENSIONS region METRICS ord.total, r.dsum, cust.n, ratio") + " ORDER BY 1");
        assertEngineAnswer("36.00|13|4", over("METRICS ord.total, r.dsum, cust.n"));
    }

    @Test
    public void theConditionComesBeforeTheMetrics() {
        assertEngineAnswer("eu|true|1|10.00|1|10.00000000 ;; eu|true|2|14.00|1|14.00000000 ;;"
            + " us|true|1|6.00|1|6.00000000 ;; null|true|1|4.00|1|4.00000000",
            over("DIMENSIONS cust.*, ord.mon METRICS ord.* WHERE cust.act AND ord.mon < 3") + " ORDER BY 1, 2, 3");
        assertEngineAnswer("24.00", over("METRICS ord.total WHERE region = 'eu'"));
    }

    @Test
    public void dimensionsAloneAreDistinctAndFactsAreNot() {
        assertEngineAnswer("eu ;; us ;; null", over("DIMENSIONS cust.region") + " ORDER BY 1");
        assertEngineAnswer("eu|1 ;; eu|2 ;; us|1 ;; null|1", over("DIMENSIONS region, mon") + " ORDER BY 1, 2");
        engine.execute("INSERT INTO o VALUES (15, 1, 7, '2024-02-01')");
        assertEngineAnswer("6.00|7.00 ;; 10.00|11.00 ;; 14.00|15.00 ;; 14.00|15.00",
            over("FACTS ord.dbl, dbl + 1 WHERE dbl > 5") + " ORDER BY 1");
        assertEngineAnswer("2|14.00", over("DIMENSIONS ord.mon FACTS ord.dbl WHERE mon = 2"));
    }

    @Test
    public void theAnswerIsARelationLikeAnyOther() {
        assertEngineAnswer("1|24.00 ;; 2|6.00 ;; 3|24.00", "WITH q AS (" + over("DIMENSIONS region METRICS total")
            + ") SELECT c.cid, q.total FROM c JOIN q ON LOWER(c.region) = q.region ORDER BY 1");
        assertEngineAnswer("eu|13 ;; us|null ;; null|null", "SELECT a.region, b.y FROM SEMANTIC_VIEW(sales"
            + " DIMENSIONS region METRICS total) a LEFT JOIN SEMANTIC_VIEW(sales DIMENSIONS region METRICS dsum)"
            + " AS b (x, y) ON a.region = b.x ORDER BY 1");
        assertEngineAnswer("24.00|6.00", over("DIMENSIONS region METRICS total")
            + " PIVOT (SUM(total) FOR region IN ('eu', 'us'))");
        engine.execute("CREATE OR REPLACE VIEW by_region AS " + over("DIMENSIONS region METRICS total"));
        assertEngineAnswer("eu|24.00 ;; us|6.00 ;; null|6.00", "SELECT * FROM by_region ORDER BY 1");
    }

    @Test
    public void whatTheClauseDoesNotTakeIsRefused() {
        assertEngineAnswer(REFUSED + "FACTS and METRICS cannot be specified in the same SEMANTIC_VIEW clause.",
            over("FACTS ord.dbl METRICS ord.total"));
        assertEngineAnswer(REFUSED + "The logical table ORD is not related to the logical table CUST at an equal or"
            + " lower level of granularity in semantic view SALES.", over("DIMENSIONS ord.mon METRICS cust.n"));
        assertEngineAnswer(REFUSED + "'ORD.PM' is private in semantic view SALES and cannot be queried.",
            over("METRICS ord.pm"));
        assertEngineAnswer(REFUSED + "'SECRET' is private in semantic view SALES and cannot be queried.",
            over("METRICS total WHERE secret > 1"));
        assertEngineAnswer(REFUSED + "invalid identifier 'ORD.NOPE'", over("METRICS ord.nope"));
        assertEngineAnswer(REFUSED + "Metric 'TOTAL' cannot be used in the DIMENSIONS clause.",
            over("DIMENSIONS ord.total"));
        assertEngineAnswer(REFUSED + "Metric 'CNT' cannot be used in the WHERE clause.",
            over("METRICS ord.total WHERE ord.cnt > 1"));
        assertEngineAnswer(REFUSED + "'REGION' is no metric, and is read in the METRICS clause inside an aggregate"
            + " function only.", over("METRICS cust.region"));
        assertEngineAnswer(REFUSED + "Subqueries are not supported in a SEMANTIC_VIEW clause.",
            over("METRICS ord.total WHERE ord.dbl > (SELECT 1)"));
        assertEngineAnswer(REFUSED + "syntax error line 1 at position 52 unexpected 'METRICS'.",
            over("METRICS ord.total METRICS ord.cnt"));
        assertEngineAnswer(REFUSED + "syntax error line 1 at position 48 unexpected 'AS'.",
            over("FACTS ord.dbl AS x"));
    }

    @Test
    public void aSemanticViewIsNoRelationOfItsOwn() {
        assertEngineAnswer(REFUSED + "Semantic view 'TEST_DB.TEST_SCHEMA.SALES' is no relation of its own: it is"
            + " queried through SEMANTIC_VIEW(...).", "SELECT * FROM sales");
    }

    @Test
    public void theWordsStayNames() {
        engine.execute("CREATE OR REPLACE TABLE semantic_view (metrics INT, dimensions INT, facts INT)");
        engine.execute("INSERT INTO semantic_view VALUES (1, 2, 3)");
        assertAnswer("1|2|3", "SELECT metrics, dimensions facts, facts metrics FROM semantic_view dimensions");
        assertAnswer("1", "SELECT semantic_view.metrics FROM semantic_view");
    }

    @Test
    public void selectOnTheViewIsEnough() {
        Assumptions.assumeFalse(isLiveSnowflake(), "the account's roles are not altered");
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("CREATE OR REPLACE ROLE svq_r");
        engine.execute("GRANT USAGE ON DATABASE test_db TO ROLE svq_r");
        engine.execute("GRANT USAGE ON SCHEMA test_db.test_schema TO ROLE svq_r");
        engine.execute("GRANT ROLE svq_r TO ROLE ACCOUNTADMIN");
        engine.execute("USE SECONDARY ROLES NONE");
        engine.execute("USE ROLE svq_r");
        assertEngineAnswer(REFUSED + "Semantic View 'TEST_DB.TEST_SCHEMA.SALES' does not exist or not authorized."
            + " Your primary role <ROLE> must have at least one privilege granted on SEMANTIC VIEW"
            + " TEST_DB.TEST_SCHEMA.SALES.", over("METRICS total"));
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("GRANT SELECT ON SEMANTIC VIEW sales TO ROLE svq_r");
        engine.execute("USE ROLE svq_r");
        assertEngineAnswer("36.00", over("METRICS total"));
        engine.execute("USE ROLE ACCOUNTADMIN");
        engine.execute("DROP ROLE svq_r");
    }
}
