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

import org.junit.jupiter.api.Test;

/**
 * What a grouped query computes inside an aggregate's argument: a correlated subquery under a conditional is computed
 * for each row, in the select list and in ORDER BY alike, and a fault of the row keeps its own sentence. The answers of
 * the correlated subqueries are the engine's own; the faults are live-verified.
 */
@AnyCorrelatedSubqueries
public class AggregateArgumentRefusalPlaceTest extends MeasuredCellsTestSupport {

    @Test
    public void theSubqueryUnderAConditional() {
        engine.execute(
            "CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute(
            "INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute(
            "CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute(
            "INSERT INTO g VALUES (5, 50), (6, 60)");
        assertEngineAnswer("true|65 ;; false|0",
            "SELECT b, MAX(IFF(b, (SELECT MAX(fz.id + g.v) FROM g), 0)) FROM fz GROUP BY b");
        assertEngineAnswer("false ;; true",
            "SELECT b FROM fz GROUP BY b ORDER BY MAX(IFF(b, (SELECT MAX(fz.id + g.v) FROM g), 0))");
        assertEngineAnswer("true|65 ;; false|null",
            "SELECT b, MAX(CASE WHEN b THEN (SELECT MAX(fz.id + g.v) FROM g) END) FROM fz GROUP BY b");
        assertEngineAnswer("true|65 ;; false|67",
            "SELECT b, SUM(COALESCE((SELECT MAX(fz.id + g.v) FROM g), 0)) FROM fz GROUP BY b");
        assertAnswer(
            "REFUSED Division by zero",
            "SELECT b, MAX(IFF(b, 1 / 0, 0)) FROM fz GROUP BY b");
        assertAnswer(
            "REFUSED Numeric value 'x' is not recognized",
            "SELECT b, MAX(IFF(b, TO_NUMBER('x'), 0)) FROM fz GROUP BY b");
        assertAnswer(
            "REFUSED Single-row subquery returns more than one row.",
            "SELECT b, MAX(IFF(b, (SELECT g.v FROM g), 0)) FROM fz GROUP BY b");
        assertEngineAnswer("true|65 ;; false|0",
            "SELECT b, MAX(IFF(b,\n (SELECT MAX(fz.id + g.v) FROM g), 0)) FROM fz GROUP BY b");
    }
}
