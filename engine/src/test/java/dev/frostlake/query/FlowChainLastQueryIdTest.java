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
 * Each stage of a {@code ->>} chain is a query of the session's own (live-verified): a later stage's LAST_QUERY_ID()
 * names the stage before it, LAST_QUERY_ID(-2) the one before that, and RESULT_SCAN reads the stage's answer - a DDL
 * stage's status row included. After the chain, LAST_QUERY_ID(-1) names the chain, which ends last, and the stages
 * follow it, the last stage first.
 */
public class FlowChainLastQueryIdTest extends MeasuredCellsTestSupport {

    @Test
    public void laterStagesNameTheStagesBeforeThem() {
        engine.execute("CREATE OR REPLACE TABLE t (a INT)");
        engine.execute("SELECT 42 AS v");
        assertCells(new String[][] {
            {"DESCRIBE TABLE t ->> SELECT \"name\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))", "A"},
            {"SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))", "A"},
            {"SELECT 1 AS a ->> SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))", "1"},
            {"SELECT 1 AS a ->> SELECT 2 AS b ->> SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID(-2)))", "1"},
            {"SELECT 1 AS a ->> SELECT 2 AS b ->> SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID(-1)))", "2"},
            {"SHOW TABLES LIKE 'T' ->> SELECT \"name\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))", "T"},
            {"CREATE OR REPLACE TABLE u (b INT) ->> SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))",
                "Table U successfully created."},
            {"SELECT 1 AS a ->> SELECT LAST_QUERY_ID() = LAST_QUERY_ID(-1)", "true"},
        });
    }

    @Test
    public void theChainEndsAfterItsStages() {
        engine.execute("SELECT 9 AS v");
        engine.execute("SELECT 5 AS a ->> SELECT 6 AS b");
        assertAnswer("6|6|5", "SELECT (SELECT $1 FROM TABLE(RESULT_SCAN(LAST_QUERY_ID(-1)))) AS m1, "
            + "(SELECT $1 FROM TABLE(RESULT_SCAN(LAST_QUERY_ID(-2)))) AS m2, "
            + "(SELECT $1 FROM TABLE(RESULT_SCAN(LAST_QUERY_ID(-3)))) AS m3");
    }
}
