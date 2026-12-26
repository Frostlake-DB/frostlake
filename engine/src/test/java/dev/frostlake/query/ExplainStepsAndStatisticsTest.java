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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What a plan leaves out and what it carries out first: a condition the table's statistics settle, a query over no row,
 * an EXISTS or an IN answered in a step of its own, the keys of a MERGE and the operator of a handler function. Plans
 * are live-verified where {@code assertPlan} asserts them.
 */
public class ExplainStepsAndStatisticsTest extends MeasuredCellsTestSupport {

    private static final String OPERATORS =
        " ->> SELECT \"step\", \"operation\", \"expressions\" FROM $1 WHERE \"step\" IS NOT NULL";

    @BeforeEach
    public void seed() {
        engine.execute("CREATE OR REPLACE TABLE e07 (n INT)");
        engine.execute("INSERT INTO e07 VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE e09 (n INT)");
        engine.execute("INSERT INTO e09 VALUES (1), (2), (3)");
        engine.execute("CREATE OR REPLACE TABLE e10 (n INT)");
    }

    private void assertPlan(final String operators, final String statement) {
        assertAnswer(operators, "EXPLAIN " + statement + OPERATORS);
    }

    private void assertEnginePlan(final String operators, final String statement) {
        assertEngineAnswer(operators, "EXPLAIN " + statement + OPERATORS);
    }

    @Test
    public void aConditionTheStatisticsProveIsDropped() {
        assertPlan("1|Result|E07.N ;; 1|TableScan|N", "SELECT n FROM e07 WHERE n > 0 AND 1 = 1");
        assertPlan("1|Result|E07.N ;; 1|TableScan|N", "SELECT n FROM e07 WHERE n > 0 OR 1 = 2");
        assertPlan("1|Result|E07.N ;; 1|Filter|E07.N > 1 ;; 1|TableScan|N",
            "SELECT n FROM e07 WHERE n > 1 AND 1 = 1 AND n < 5");
        assertPlan("1|Result|null ;; 1|Generator|0", "SELECT n FROM e07 WHERE n IS NULL");
        assertPlan("1|Result|1 ;; 1|Aggregate|null ;; 1|Generator|3", "SELECT DISTINCT 1 FROM e09 WHERE n > 0");
    }

    @Test
    public void aConditionTheStatisticsLeaveOpenIsKept() {
        engine.execute("INSERT INTO e07 VALUES (NULL)");
        assertEnginePlan("1|Result|E07.N ;; 1|Filter|E07.N > 0 ;; 1|TableScan|N", "SELECT n FROM e07 WHERE n > 0");
        assertEnginePlan("1|Result|E07.N ;; 1|Filter|E07.N IS NULL ;; 1|TableScan|N",
            "SELECT n FROM e07 WHERE n IS NULL");
    }

    @Test
    public void aGroupedQueryOverNoRowReadsAGenerator() {
        assertPlan("1|Result|null ;; 1|Generator|0", "SELECT n, COUNT(*) FROM e07 WHERE 1 = 2 GROUP BY n");
        assertPlan("1|Result|null ;; 1|Generator|0", "SELECT n, COUNT(*) FROM e07 WHERE FALSE GROUP BY n");
    }

    @Test
    public void anOperandReadingNoRowIsLeftOutOfAUnionAll() {
        assertPlan("1|Result|E09.N ;; 1|TableScan|N",
            "SELECT n FROM e07 WHERE 1 = 2 UNION ALL SELECT n FROM e09");
        assertEnginePlan("1|Result|UNION_ALL(E09.N, E07.N) ;; 1|UnionAll|null ;; 1|TableScan|N ;; 1|TableScan|N",
            "SELECT n FROM e07 WHERE 1 = 2 UNION ALL SELECT n FROM e09 UNION ALL SELECT n FROM e07");
    }

    @Test
    public void aDerivedTableOfColumnsHoldsItsTablesRows() {
        assertPlan("1|Result|1 ;; 1|Aggregate|null ;; 1|Generator|3", "SELECT DISTINCT 1 FROM (SELECT n FROM e09)");
    }

    @Test
    public void anExistsIsAStepOfItsOwn() {
        assertPlan("1|Result|null ;; 1|Generator|1 ;; 2|Result|1 ;; 2|Filter|Subquery(Step1) > 0 ;; "
            + "2|ValuesClause|()", "SELECT 1 WHERE EXISTS (SELECT 1 FROM e07)");
        assertPlan("1|Result|null ;; 1|Generator|0 ;; 2|Result|1 ;; 2|Filter|Subquery(Step1) > 0 ;; "
            + "2|ValuesClause|()", "SELECT 1 WHERE EXISTS (SELECT 1 FROM e10)");
        assertPlan("1|Result|null ;; 1|Generator|1 ;; 2|Result|1 ;; 2|Filter|Subquery(Step1) = 0 ;; "
            + "2|ValuesClause|()", "SELECT 1 WHERE NOT EXISTS (SELECT 1 FROM e07)");
        assertPlan("1|Result|null ;; 1|Generator|1 ;; 2|Result|E07.N ;; 2|Filter|Subquery(Step1) > 0 ;; "
            + "2|TableScan|N", "SELECT n FROM e07 WHERE EXISTS (SELECT 1 FROM e09)");
        assertPlan("1|Result|null ;; 1|Limit|rowCount: 1 ;; 1|Filter|E07.N > 1 ;; 1|TableScan|N ;; 2|Result|1 ;; "
            + "2|Filter|Subquery(Step1) > 0 ;; 2|ValuesClause|()",
            "SELECT 1 WHERE EXISTS (SELECT n FROM e07 WHERE n > 1)");
        assertPlan("1|Result|null ;; 1|Limit|rowCount: 1 ;; 1|Filter|1 = E07.N ;; 1|TableScan|N ;; 2|Result|1 ;; "
            + "2|Filter|Subquery(Step1) > 0 ;; 2|ValuesClause|()", "SELECT 1 WHERE 1 IN (SELECT n FROM e07)");
    }

    /** The JSON plan lists each step's operators apart, and the TEXT plan numbers them by step. */
    @Test
    public void theOtherFormatsTellTheStepsApart() {
        assertEngineAnswer("{\"GlobalStats\":{\"partitionsTotal\":0,\"partitionsAssigned\":0,\"bytesAssigned\":0},"
                + "\"Operations\":[[{\"id\":0,\"operation\":\"Result\"},{\"id\":1,\"operation\":\"Generator\","
                + "\"expressions\":[\"1\"],\"parentOperators\":[0]}],[{\"id\":0,\"operation\":\"Result\","
                + "\"expressions\":[\"1\"]},{\"id\":1,\"operation\":\"Filter\","
                + "\"expressions\":[\"Subquery(Step1) > 0\"],"
                + "\"parentOperators\":[0]},{\"id\":2,\"operation\":\"ValuesClause\",\"expressions\":[\"()\"],"
                + "\"parentOperators\":[1]}]]}",
            "EXPLAIN USING JSON SELECT 1 WHERE EXISTS (SELECT 1 FROM e07)");
    }

    @Test
    public void aDeletingMergeOfOneValueFiltersItsTarget() {
        engine.execute("CREATE OR REPLACE TABLE mk (k INT, a INT)");
        engine.execute("INSERT INTO mk VALUES (NULL, 1), (2, 3)");
        assertPlan("1|Result|number of rows deleted ;; 1|Merge|null ;; 1|CartesianJoin|null ;; 1|Filter|MK.K = 1 ;; "
            + "1|TableScan|K ;; 1|ValuesClause|()", "MERGE INTO mk USING VALUES (1) s (x) ON mk.k = s.x WHEN MATCHED THEN DELETE");
    }

    @Test
    public void aHandlerFunctionIsAnOperatorOfItsOwn() {
        engine.execute("CREATE OR REPLACE FUNCTION fnjv(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'C.f' AS "
            + "'class C { public static int f(int x) { return x; } }'");
        assertPlan("1|Result|(FNJV(X NUMBER)) > 0 ;; 1|ExtensionFunction|FNJV ;; 1|ValuesClause|()",
            "SELECT fnjv(1) > 0");
    }
}
