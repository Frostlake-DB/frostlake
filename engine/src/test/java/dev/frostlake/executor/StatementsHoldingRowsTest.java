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

package dev.frostlake.executor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which requests hold a statement whose SYSTEM$WAIT gives the engine up: one that calls the function and has read
 * no rows it goes on over - a query that reads no relation, a CALL. A statement that changes anything, and a query
 * that reads a relation, keeps the engine for its wait, and the statements a block carries are judged as each
 * begins.
 */
public class StatementsHoldingRowsTest {

    private static void waitsReleased(final boolean expected, final String sql) {
        assertEquals(expected, StatementsHoldingRows.waitsReleased(sql), sql);
    }

    @Test
    public void aWaitThatHasReadNothingGivesTheEngineUp() {
        waitsReleased(true, "SELECT SYSTEM$WAIT(1)");
        waitsReleased(true, "select system$wait(2, 'SECONDS') AS w, CURRENT_DATE()");
        waitsReleased(true, "CALL SYSTEM$WAIT(1)");
        waitsReleased(true, "SELECT 1 FROM t; SELECT SYSTEM$WAIT(1)");
        waitsReleased(true, "SET waited = SYSTEM$WAIT(1)");
    }

    @Test
    public void aWaitOverRowsKeepsTheEngine() {
        waitsReleased(false, "SELECT SYSTEM$WAIT(1) FROM t");
        waitsReleased(false, "SELECT SYSTEM$WAIT(1), (SELECT COUNT(*) FROM t)");
        waitsReleased(false, "WITH c AS (SELECT 1 AS a) SELECT SYSTEM$WAIT(1)");
        waitsReleased(false, "SELECT SYSTEM$WAIT(1) FROM TABLE(GENERATOR(ROWCOUNT => 3))");
        waitsReleased(false, "UPDATE t SET note = SYSTEM$WAIT(1)");
        waitsReleased(false, "INSERT INTO t SELECT SYSTEM$WAIT(1)");
        waitsReleased(false, "DELETE FROM t WHERE SYSTEM$WAIT(1) IS NOT NULL");
        waitsReleased(false, "CREATE TABLE made AS SELECT SYSTEM$WAIT(1) AS w");
        waitsReleased(false, "EXPLAIN SELECT SYSTEM$WAIT(1)");
    }

    @Test
    public void aTextThatCallsNoWaitIsNone() {
        waitsReleased(false, "SELECT 1");
        waitsReleased(false, "SELECT 'SYSTEM$WAIT(1)'");
        waitsReleased(false, "SELECT SYSTEM$TYPEOF(1)");
        waitsReleased(false, "this is not sql SYSTEM$WAIT(1)");
    }

    @Test
    public void theStatementsABlockCarriesAreJudgedAsEachBegins() {
        waitsReleased(false, "BEGIN UPDATE t SET a = 1; CALL SYSTEM$WAIT(1); END");
        waitsReleased(false, "EXECUTE IMMEDIATE 'SELECT SYSTEM$WAIT(1)'");
    }
}
