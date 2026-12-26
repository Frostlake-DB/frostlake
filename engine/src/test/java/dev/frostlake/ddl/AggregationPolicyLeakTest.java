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
package dev.frostlake.ddl;

import org.junit.jupiter.api.Test;

/**
 * An expression that tells a value of a relation under an aggregation policy is refused by its text: an aggregate
 * that hands a value out, and a group key told beside an aggregate by more than a sum or a text.
 */
public class AggregationPolicyLeakTest extends AggregationPolicyCases {

    @Test
    public void anAggregateHandingAValueOutIsRefused() {
        assertLeaks("M", "SELECT MAX(sal) AS m FROM g");
        assertLeaks("MAX(SAL) + 1", "SELECT MAX(sal) + 1 FROM g");
        assertLeaks("M", "SELECT MAX(sal) + 1 AS m FROM g");
        assertLeaks("ROUND(MAX(G.SAL))", "SELECT ROUND(max(g.sal)) FROM g");
        assertLeaks("MAX(SAL)", "SELECT dept, MAX(sal), MIN(sal) FROM g GROUP BY dept");
        assertLeaks("MAX(1)", "SELECT MAX(1) FROM g");
        assertLeaks("LISTAGG(DEPT, ',') WITHIN GROUP (ORDER BY SAL)",
            "SELECT LISTAGG(dept, ',') WITHIN GROUP (ORDER BY sal) FROM g");
        assertLeaks("PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY SAL)",
            "SELECT PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY sal) FROM g");
        assertLeaks("MIN_BY(SAL, EID)", "SELECT MIN_BY(sal, eid) FROM g");
        assertLeaks("BOOLAND_AGG(SAL > 1)", "SELECT BOOLAND_AGG(sal > 1) FROM g");
        assertLeaks("BITOR_AGG(SAL)", "SELECT BITOR_AGG(sal) FROM g");
        assertLeaks("CORR(SAL, EID)", "SELECT CORR(sal, eid) FROM g");
        assertLeaks("VAR_POP(SAL)", "SELECT VAR_POP(sal) FROM g");
        assertLeaks("COUNT_IF(SAL > 1)", "SELECT COUNT_IF(sal > 1) FROM g");
        assertLeaks("APPROX_PERCENTILE(SAL, 0.5)", "SELECT APPROX_PERCENTILE(sal, 0.5) FROM g");
        assertLeaks("OBJECT_AGG(EID::VARCHAR, SAL::VARIANT)", "SELECT OBJECT_AGG(eid::varchar, sal::variant) FROM g");
        assertLeaks("MODE(SAL)", "SELECT MODE(sal) FROM g");
        assertLeaks("ANY_VALUE(SAL)", "SELECT ANY_VALUE(sal) FROM g");
        assertLeaks("SUM(DISTINCT SAL)",
            "SELECT STDDEV_SAMP(sal), COUNT(DISTINCT sal), SUM(DISTINCT sal),"
                + " AVG(DISTINCT sal) FROM g");
        assertLeaks("ARRAY_UNION_AGG(ARRAY_CONSTRUCT(SAL))", "SELECT ARRAY_UNION_AGG(ARRAY_CONSTRUCT(sal)) FROM g");
        assertLeaks("AVG(DISTINCT SAL)", "SELECT AVG(DISTINCT sal) FROM g");
        assertLeaks("VARIANCE_SAMP(SAL)", "SELECT VARIANCE_SAMP(sal) FROM g");
        assertLeaks("APPROXIMATE_COUNT_DISTINCT(SAL)", "SELECT APPROXIMATE_COUNT_DISTINCT(sal) FROM g");
        assertLeaks("STDDEV(DISTINCT SAL)", "SELECT STDDEV(DISTINCT sal) FROM g");
        assertLeaks("MAX( SAL )", "SELECT count( distinct   sal ), max( sal ) FROM g");
        assertLeaks("MAX(SAL)*2", "SELECT MAX(sal)*2 FROM g");
        assertLeaks("MAX(SAL)::VARCHAR", "SELECT MAX(sal)::VARCHAR FROM g");
        assertLeaks("CASE WHEN MAX(SAL) > 1 THEN 'X' END", "SELECT CASE WHEN MAX(sal) > 1 THEN 'x' END FROM g");
        assertLeaks("MAX(DISTINCT SAL)", "SELECT MAX(DISTINCT sal) FROM g");
        assertLeaks("LISTAGG(DISTINCT DEPT, ',')", "SELECT LISTAGG(DISTINCT dept, ',') FROM g");
        assertLeaks("ARRAY_AGG(SAL)[0]", "SELECT ARRAY_AGG(sal)[0] FROM g");
        assertLeaks("-MAX(SAL)", "SELECT -MAX(sal) FROM g");
        assertLeaks("MAX(DEPT) || '-'", "SELECT MAX(dept) || '-' FROM g");
    }

    @Test
    public void whatOnlyCountsAddsOrAveragesIsAnswered() {
        assertRows("[8,8]", "SELECT APPROX_COUNT_DISTINCT(sal), HLL(sal) FROM g");
        assertRows("[45.000000,360,8,8]",
            "SELECT AVG(sal), SUM(sal), COUNT(DISTINCT dept, sal), COUNT(sal, eid) FROM g");
        assertRows("[8]", "SELECT HLL_ESTIMATE(HLL_ACCUMULATE(sal)) FROM g");
    }

    /** A column list of a CTE, a recursive one or a view names it, that of a derived table does not. */
    @Test
    public void theNameAnOffendingItemIsGivenIsQuoted() {
        assertLeaks("a b", "SELECT MAX(sal) AS \"a b\" FROM g");
        assertLeaks("low", "SELECT MAX(sal) AS \"low\" FROM g");
        assertLeaks("Q", "WITH c (q) AS (SELECT MAX(sal) FROM g) SELECT * FROM c");
        assertLeaks("MAX(SAL)", "SELECT * FROM (SELECT MAX(sal) FROM g) d (q)");
        assertLeaks("E",
            "WITH RECURSIVE r (e) AS (SELECT MAX(eid) FROM g UNION ALL SELECT e - 1"
                + " FROM r WHERE e > 7) SELECT COUNT(*) FROM r");
        assertLeaks("M", "CREATE TABLE made (q) AS SELECT MAX(sal) m FROM g");
        assertLeaks("m x", "SELECT dept AS d, max( sal ) AS \"m x\", COUNT(*) FROM g GROUP BY d");
        engine.execute("CREATE VIEW nv (q) AS SELECT MAX(sal) FROM g");
        assertLeaks("Q", "SELECT * FROM nv");
    }

    @Test
    public void anInnerSelectIsRefusedWhateverIsReadOfIt() {
        assertLeaks("MAX(SAL)", "SELECT * FROM (SELECT MAX(sal) FROM g)");
        assertLeaks("MAX(SAL)", "SELECT COUNT(*) FROM (SELECT MAX(sal) FROM g GROUP BY dept)");
        assertLeaks("M", "SELECT 1 FROM (SELECT MAX(sal) m, COUNT(*) c FROM g)");
        assertLeaks("M", "SELECT c FROM (SELECT MAX(sal) m, COUNT(*) c FROM g)");
        assertLeaks("M", "WITH c AS (SELECT MAX(sal) m FROM g) SELECT m FROM c");
        assertLeaks("MAX(SAL)", "SELECT MAX(sal) FROM (SELECT sal FROM g)");
        assertLeaks("MAX(S)", "SELECT MAX(s) FROM (SELECT sal + 1 AS s FROM g) q");
        assertLeaks("MAX(SAL)", "SELECT MAX(sal) FROM v");
        assertLeaks("MAX(G.SAL)", "SELECT MAX(g.sal) FROM g JOIN open_t o ON g.dept = o.dept");
        assertLeaks("MAX(O.TITLE)", "SELECT MAX(o.title) FROM g JOIN open_t o ON g.dept = o.dept");
        assertLeaks("MM", "SELECT (SELECT * FROM (SELECT MAX(sal) mm FROM g))");
        assertLeaks("MAX(SAL)", "SELECT * FROM (SELECT * FROM (SELECT max(sal) FROM g))");
        assertLeaks("M", "SELECT COUNT(*) FROM g, (SELECT MAX(sal) m FROM g) q");
        assertLeaks("M", "SELECT sal FROM g, (SELECT MAX(sal) m FROM g) q");
    }

    @Test
    public void aHavingIsQuotedWhole() {
        assertLeaks("((MAX(G.SAL)) > 1) AND (COUNT(*) > 0)",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING MAX(sal) > 1 AND COUNT(*) > 0");
        assertLeaks("(COUNT(*) > 0) AND (((MIN(G.SAL)) + 1) > 5)",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING COUNT(*) > 0 AND"
                + " MIN(sal) + 1 > 5");
        assertLeaks("(MAX(X.SAL)) > 1", "SELECT dept, COUNT(*) FROM g x GROUP BY dept HAVING MAX(sal) > 1");
        assertLeaks("(MAX(G.SAL)) = (MIN(G.SAL))",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING MAX(sal) = MIN(sal)");
        assertLeaks("(NOT((MAX(G.SAL)) > 1)) OR (G.DEPT = 'a')",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING NOT MAX(sal) > 1 OR dept = 'a'");
        assertLeaks("(MAX(G.DEPT)) = 'a'", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING MAX(dept) = 'a'");
        assertLeaks("(MAX(G.SAL)) > 1", "SELECT COUNT(*) FROM g HAVING MAX(sal) > 1");
        assertLeaks("(MAX(G.SAL)) > 1",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING MAX(sal) > 1 ORDER BY MAX(sal)");
        assertLeaks("(MAX(V.SAL)) > 1", "SELECT dept, COUNT(*) FROM v GROUP BY dept HAVING MAX(sal) > 1");
        assertLeaks("(MAX(\"values\".SAL)) > 1",
            "SELECT dept, COUNT(*) FROM (SELECT * FROM g) GROUP BY dept HAVING MAX(sal) > 1");
        assertLeaks("(G.DEPT IS NULL) OR (COUNT(*) > 100)",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept IS NULL OR"
                + " COUNT(*) > 100 ORDER BY 1");
        assertLeaks("(MAX(O.TITLE)) > 'a'",
            "SELECT g.dept, COUNT(*) FROM g JOIN open_t o ON g.dept = o.dept GROUP BY"
                + " g.dept HAVING MAX(o.title) > 'a'");
        assertLeaks("(MAX(G.SAL)) > 1", "SELECT COUNT(*) FROM (SELECT dept FROM g GROUP BY dept HAVING MAX(sal) > 1)");
        assertLeaks("(G.DEPT = 'a') AND (COUNT(*) > 0)",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept = 'a' AND COUNT(*)"
                + " > 0 ORDER BY 1");
        assertLeaks("COUNT(*) > (LENGTH(G.DEPT))",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING COUNT(*) > LENGTH(dept)"
                + " ORDER BY 1");
        assertLeaks("(G.DEPT = 'a') AND ((MAX(G.SAL)) > 1)",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING dept = 'a' AND MAX(sal) > 1");
        assertLeaks("G.EID > COUNT(*)", "SELECT eid, COUNT(*) FROM g GROUP BY eid HAVING eid > COUNT(*)");
        assertLeaks("(G.EID + COUNT(*)) > 1", "SELECT eid, COUNT(*) FROM g GROUP BY eid HAVING eid + COUNT(*) > 1");
        assertLeaks("(ANY_VALUE(G.SAL)) > 1", "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING ANY_VALUE(sal) > 1");
        assertLeaks("(ARRAY_SIZE(ARRAY_AGG(G.SAL))) > 1",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING ARRAY_SIZE(ARRAY_AGG(sal)) > 1");
        assertLeaks("(SUM(DISTINCT G.SAL)) > 1",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept HAVING SUM(DISTINCT sal) > 1");
    }

    @Test
    public void anOrderByKeyIsQuotedAlone() {
        assertLeaks("MAX(G.SAL) DESC NULLS FIRST",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY MAX(sal) DESC");
        assertLeaks("MAX(G.SAL) DESC NULLS LAST",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY dept, MAX(sal) DESC"
                + " NULLS LAST, MIN(sal)");
        assertLeaks("(MAX(G.SAL)) + 1 ASC NULLS FIRST",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY MAX(sal) + 1 NULLS FIRST");
        assertLeaks("MAX(G.SAL) ASC NULLS LAST",
            "SELECT COUNT(*) FROM (SELECT dept FROM g GROUP BY dept ORDER BY MAX(sal))");
        assertLeaks("(LENGTH(DEPT)) + COUNT(*) ASC NULLS LAST",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY LENGTH(dept) + COUNT(*)");
        assertLeaks("IFF(DEPT = 'a', COUNT(*), 0) ASC NULLS LAST",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY IFF(dept = 'a', COUNT(*), 0)");
        assertLeaks("MAX(G.SAL) ASC NULLS LAST", "SELECT COUNT(*) FROM g ORDER BY MAX(sal)");
        assertLeaks("MAX(G.SAL) ASC NULLS LAST",
            "SELECT dept, COUNT(*) FROM g GROUP BY ROLLUP (dept) ORDER BY MAX(sal)");
    }

    @Test
    public void aQualifyIsQuotedWhole() {
        assertLeaks("(RANK() OVER (ORDER BY MAX(G.SAL) ASC NULLS LAST) = 1) AND (G.DEPT = 'a')",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept QUALIFY RANK() OVER (ORDER BY"
                + " MAX(sal)) = 1 AND dept = 'a'");
        assertLeaks("(RANK() OVER (ORDER BY G.DEPT ASC NULLS LAST) = 1) AND ((MAX(G.SAL)) > 1)",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept QUALIFY RANK() OVER (ORDER BY"
                + " dept) = 1 AND MAX(sal) > 1");
    }

    @Test
    public void aKeyBesideAnAggregateIsToldOnlyBySumsAndTexts() {
        assertLeaks("EID * 2 + COUNT(*)", "SELECT eid * 2 + COUNT(*) FROM g GROUP BY eid ORDER BY 1");
        assertLeaks("(COUNT(*) + 1) * EID", "SELECT (COUNT(*) + 1) * eid FROM g GROUP BY eid ORDER BY 1");
        assertLeaks("EID > COUNT(*)", "SELECT eid > COUNT(*) FROM g GROUP BY eid ORDER BY 1");
        assertLeaks("DEPT = 'A' AND COUNT(*) > 1",
            "SELECT dept = 'a' AND COUNT(*) > 1 FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("IFF(EID > 1, COUNT(*), 0)", "SELECT IFF(eid > 1, COUNT(*), 0) FROM g GROUP BY eid ORDER BY 1");
        assertLeaks("IFF(COUNT(*) > 1, DEPT, 'X')",
            "SELECT IFF(COUNT(*) > 1, dept, 'x') FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("CASE DEPT WHEN 'A' THEN COUNT(*) END",
            "SELECT CASE dept WHEN 'a' THEN COUNT(*) END FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("NVL(DEPT, COUNT(*)::VARCHAR)",
            "SELECT NVL(dept, COUNT(*)::VARCHAR) FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("LENGTH(DEPT) + COUNT(*)", "SELECT LENGTH(dept) + COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("LENGTH(DEPT) + COUNT(*)",
            "SELECT LENGTH(dept) + COUNT(*) FROM g GROUP BY LENGTH(dept) ORDER BY 1");
        assertLeaks("GROUPING(DEPT) + COUNT(*)", "SELECT GROUPING(dept) + COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("EID::VARCHAR || COUNT(*)", "SELECT eid::VARCHAR || COUNT(*) FROM g GROUP BY eid ORDER BY 1");
        assertLeaks("ARRAY_CONSTRUCT(DEPT, COUNT(*))",
            "SELECT ARRAY_CONSTRUCT(dept, COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("-EID + COUNT(*)", "SELECT -eid + COUNT(*) FROM g GROUP BY eid ORDER BY 1");
        assertLeaks("LENGTH(DEPT) + SUM(LENGTH(DEPT))",
            "SELECT LENGTH(dept) + SUM(LENGTH(dept)) FROM g GROUP BY dept");
        assertLeaks("SUBSTR(DEPT, 1, 1) || COUNT(*)",
            "SELECT SUBSTR(dept, 1, 1) || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("DEPT || SUM(LENGTH(DEPT))", "SELECT dept || SUM(LENGTH(dept)) FROM g GROUP BY dept ORDER BY 1");
        assertLeaks("(EID + COUNT(*))::VARCHAR", "SELECT (eid + COUNT(*))::VARCHAR FROM g GROUP BY eid");
        assertLeaks("ABS(EID) + COUNT(*)", "SELECT ABS(eid) + COUNT(*) FROM g GROUP BY eid");
        assertLeaks("EID * COUNT(*)", "SELECT eid * COUNT(*) FROM g GROUP BY eid");
        assertLeaks("COALESCE(DEPT, 'X') || COUNT(*)", "SELECT COALESCE(dept, 'x') || COUNT(*) FROM g GROUP BY dept");
        assertLeaks("LENGTH(DEPT) + RANK() OVER (ORDER BY COUNT(*))",
            "SELECT LENGTH(dept) + RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY"
                + " dept ORDER BY 1");
        assertRows("[a,25.000000,a100,104] [null,65.000000,null,264]",
            "SELECT dept, SUM(sal) / COUNT(*), dept || SUM(sal), COUNT(*) + SUM(sal)"
                + " FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a-4] [null]", "SELECT dept || '-' || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[A4] [null]", "SELECT UPPER(dept) || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[A4] [null]", "SELECT UPPER(dept || COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a4] [null]", "SELECT CONCAT(dept, COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a4A] [null]", "SELECT CONCAT(dept, COUNT(*), UPPER(dept)) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[null]", "SELECT eid + COUNT(*) FROM g GROUP BY eid ORDER BY 1");
        assertRows("[null]", "SELECT COUNT(*) + eid FROM g GROUP BY eid ORDER BY 1");
        assertRows("[A4] [null]", "SELECT UPPER(dept) || COUNT(*) FROM g GROUP BY UPPER(dept) ORDER BY 1");
        assertRows("[a4] [null]", "SELECT dept::VARCHAR || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a,4,a4] [null,4,null]", "SELECT dept x, COUNT(*) c, x || c FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a,4,A4] [null,4,null]",
            "SELECT dept x, COUNT(*) c, UPPER(x) || c FROM g GROUP BY dept ORDER BY 1");
        assertRows("[null]", "SELECT eid - COUNT(*) FROM g GROUP BY eid");
        assertRows("[a4] [null]", "SELECT LOWER(dept) || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a4] [null]", "SELECT TRIM(dept) || COUNT(*) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[a-4] [null]", "SELECT CONCAT_WS('-', dept, COUNT(*)) FROM g GROUP BY dept ORDER BY 1");
        assertRows("[null]", "SELECT COUNT(*) * 2 + eid FROM g GROUP BY eid");
        assertRows("[25.000000a] [null]", "SELECT (SUM(sal) / COUNT(*)) || dept FROM g GROUP BY dept ORDER BY 1");
        assertRows("[null]", "SELECT ROUND(eid + COUNT(*)) FROM g GROUP BY eid");
        assertRows("[null]", "SELECT eid + 1.5 + COUNT(*) FROM g GROUP BY eid");
        assertRows("[a,4,5] [null,4,null]", "SELECT dept x, COUNT(*) c, LENGTH(x) + c FROM g GROUP BY dept");
        assertRows("[a,4,4] [null,4,0]", "SELECT dept x, COUNT(*) c, IFF(x = 'a', c, 0) FROM g GROUP BY dept");
        assertRows("[5] [5]",
            "SELECT COUNT(*) + RANK() OVER (ORDER BY COUNT(*)) FROM g GROUP BY dept"
                + " ORDER BY 1");
    }

    /** Names come before policies, items before HAVING, and that before ORDER BY. */
    @Test
    public void theFirstOffenceIsReported() {
        assertLeaks("MAX(SAL)", "SELECT dept, MAX(sal) FROM g GROUP BY dept HAVING MIN(sal) > 1 ORDER BY MAX(sal)");
        assertLeaks("MAX(SAL)", "SELECT dept, MAX(sal) FROM g GROUP BY ROLLUP (dept)");
        assertLeaks("(MAX(G.SAL)) > 1", "SELECT COUNT(*) FROM g GROUP BY ROLLUP (dept) HAVING MAX(sal) > 1");
        assertRefused("SQL compilation error:\n[G.DEPT] is not a valid group by expression",
            "SELECT dept, COUNT(*) FROM g");
        assertLeaks("MAX(SAL)", "SELECT MAX(sal), eid FROM g");
        assertLeaks("MAX(SAL) + 'X'", "SELECT dept, MAX(sal) + 'x' FROM g GROUP BY dept");
        assertRefused("SQL compilation error:\nWindow function type [ROW_NUMBER] requires ORDER BY in window"
            + " specification.",
            "SELECT ROW_NUMBER() OVER () FROM g");
        assertRefused("SQL compilation error:\nUnknown function NOSUCHFN.", "SELECT NOSUCHFN(sal) FROM g");
        assertRefused("SQL compilation error:\n[G.EID] is not a valid order by expression",
            "SELECT dept, COUNT(*) FROM g GROUP BY dept ORDER BY eid");
    }
}
