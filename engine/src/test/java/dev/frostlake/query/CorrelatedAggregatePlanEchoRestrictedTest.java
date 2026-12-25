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
 * How the aggregate of a query around a subquery is named where the subquery may not stand. The refusal
 * echoes the call as the plan computes it, so with the rewrites the plan has made by then: an AVG is the sum
 * over the count at the width its argument gives it - {@code SCALED_ROUND_INT_DIVIDE(SUM(FZ.ID), COUNT(FZ.ID))}
 * over an INTEGER, a cast SUM over the COUNT for a narrow NUMBER, a FLOAT division for a FLOAT or a text - a
 * MEDIAN is its 0.5 percentile over the argument cast three decimals wider, a COUNT_IF the SUM of an IFF. A
 * condition counted by keeps its predicates as they are and casts only the values beside them: a BOOLEAN
 * column alone is {@code CAST(FZ.B AS BOOLEAN)}, {@code b OR n > 5} is {@code (CAST(FZ.B AS BOOLEAN)) OR
 * (FZ.N > 5)}. A distinct count and an approximate percentile are named by both of their steps, the boolean
 * aggregates by the extreme or the sum they are. An argument of a type the call does not take is refused for
 * that, at the call, before the subquery's place is judged. Every answer is live-verified.
 */
public class CorrelatedAggregatePlanEchoRestrictedTest extends MeasuredCellsTestSupport {

    @Test
    public void everyOtherAggregateAsThePlanHoldsIt() {
        engine.execute(
            "CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN, s VARCHAR, f FLOAT, d NUMBER(10,2), dt DATE, va "
                + "VARIANT, n5 NUMBER(5,0), n38 NUMBER(38,10), ts TIMESTAMP_NTZ, n20 NUMBER(20,0), n21 NUMBER(21,0), "
                + "n109 NUMBER(10,9), n3837 NUMBER(38,37), n242 NUMBER(24,2), n232 NUMBER(23,2))");
        engine.execute(
            "INSERT INTO fz SELECT 5, TRUE, 'a', 1.5, 2.25, '2020-01-01'::DATE, PARSE_JSON('1'), 5, 1.5, "
                + "'2020-01-01'::TIMESTAMP_NTZ, 5, 5, 1.5, 1.5, 1.5, 1.5");
        engine.execute(
            "INSERT INTO fz SELECT 7, FALSE, 'b', 2.5, 3.25, '2020-01-02'::DATE, PARSE_JSON('2'), 7, 2.5, "
                + "'2020-01-02'::TIMESTAMP_NTZ, 7, 7, 2.5, 2.5, 2.5, 2.5");
        engine.execute(
            "CREATE OR REPLACE TABLE g (id INT, v INT, s VARCHAR)");
        engine.execute(
            "INSERT INTO g VALUES (5, 50, 'a'), (6, 60, 'c')");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(FZ.ID)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(FZ.F)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.f) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(CAST(FZ.S AS "
                + "FLOAT))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.s) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(DISTINCT "
                + "FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(DISTINCT fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(FZ.D)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.d) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(CAST(FZ.VA "
                + "AS FLOAT))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.va) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: error line 1 at position 39 | Invalid argument types for function "
                + "'SUM': (BOOLEAN)",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.b) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [COUNT(FZ.ID)] "
                + "can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [COUNT(DISTINCT "
                + "FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(DISTINCT fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [COUNT(FZ.ID, "
                + "FZ.B)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(fz.id, fz.b) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [COUNT(DISTINCT "
                + "FZ.ID, FZ.B)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(DISTINCT fz.id, fz.b) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Object 'FZ' does not exist or not authorized.",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(fz.*) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MIN(FZ.S)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MIN(fz.s) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MAX(FZ.S)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.s) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MIN(FZ.DT)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MIN(fz.dt) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[ANY_VALUE(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ANY_VALUE(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MODE(FZ.ID)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MODE(fz.id) FROM g)");
        assertRefusedHolding(
            "Subquery containing correlated aggregate function [",
            "SELECT id FROM fz WHERE EXISTS (SELECT KURTOSIS(fz.id) FROM g)");
        assertRefusedHolding(
            "Subquery containing correlated aggregate function [",
            "SELECT id FROM fz WHERE EXISTS (SELECT SKEW(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [LISTAGG(FZ.S)] "
                + "can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT LISTAGG(fz.s) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [LISTAGG(FZ.S, ',"
                + "')] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT LISTAGG(fz.s, ',') FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [LISTAGG(DISTINCT "
                + "FZ.S, ',')] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT LISTAGG(DISTINCT fz.s, ',') WITHIN GROUP (ORDER BY fz.s) FROM "
                + "g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[ARRAY_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ARRAY_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[ARRAY_AGG(DISTINCT FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ARRAY_AGG(DISTINCT fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[ARRAY_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ARRAY_AGG(fz.id) WITHIN GROUP (ORDER BY fz.id DESC) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[ARRAY_UNIQUE_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ARRAY_UNIQUE_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [OBJECT_AGG(FZ.S, "
                + "FZ.VA)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT OBJECT_AGG(fz.s, fz.va) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [ARRAYAGG(FZ.ID)] "
                + "can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ARRAYAGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MIN(FZ.B)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BOOLAND_AGG(fz.b) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MAX(FZ.B)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BOOLOR_AGG(fz.b) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [(SUM(IFF((FZ.B) "
                + "= TRUE, 1, IFF(FZ.B IS NULL, SYSTEM$NULL_TO_FIXED(null), 0)))) = 1] can only appear in having or "
                + "select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BOOLXOR_AGG(fz.b) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MIN(CAST(FZ.ID "
                + "<> 0 AS BOOLEAN))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BOOLAND_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[BITAND_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BITAND_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[BITOR_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BITOR_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[BITXOR_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BITXOR_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[BIT_AND_AGG(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT BIT_AND_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[HLL_ESTIMATE(HLL_ACCUMULATE(FZ.ID))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT APPROX_COUNT_DISTINCT(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[HLL_ESTIMATE(HLL_ACCUMULATE(FZ.ID))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT HLL(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[APPROX_PERCENTILE_ESTIMATE(APPROX_PERCENTILE_ACCUMULATE(CAST(FZ.ID AS FLOAT)), CAST(0.5 AS "
                + "FLOAT))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT APPROX_PERCENTILE(fz.id, 0.5) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[APPROX_TOP_K(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT APPROX_TOP_K(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[APPROX_TOP_K(FZ.ID, 2)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT APPROX_TOP_K(fz.id, 2) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[HLL_ACCUMULATE(FZ.ID)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT HLL_ACCUMULATE(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MAX_BY(FZ.ID, "
                + "FZ.F)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MAX_BY(fz.id, fz.f) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MIN_BY(FZ.ID, "
                + "FZ.F)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MIN_BY(fz.id, fz.f) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MAX_BY(FZ.ID, "
                + "FZ.F, 2)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MAX_BY(fz.id, fz.f, 2) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [HASH_AGG(FZ.ID)] "
                + "can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT HASH_AGG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Object 'FZ' does not exist or not authorized.",
            "SELECT id FROM fz WHERE EXISTS (SELECT HASH_AGG(fz.*) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[SCALED_ROUND_INT_DIVIDE(SUM(FZ.ID), COUNT(FZ.ID))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT ZEROIFNULL(AVG(fz.id)) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [MAX(FZ.ID)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id), AVG(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[SCALED_ROUND_INT_DIVIDE(SUM(FZ.ID), COUNT(FZ.ID))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT AVG(fz.id), MAX(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [SUM(FZ.ID)] can "
                + "only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.id) / COUNT(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[PERCENTILE_CONT(CAST(FZ.ID AS NUMBER(38,3)), 0.5)] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT NVL(MEDIAN(fz.id), 0) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                + "[SUM(IFF(CAST(FZ.B AS BOOLEAN), 1, 0))] can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT_IF(fz.b) + COUNT(fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Subquery containing correlated aggregate function [COUNT(FZ.ID)] "
                + "can only appear in having or select clause",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(fz.id) + COUNT_IF(fz.b) FROM g)");
        assertEngineAnswer(
            "REFUSED SQL compilation error: | Unknown function MINHASH.",
            "SELECT id FROM fz WHERE EXISTS (SELECT MINHASH(5, fz.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | GROUPING function without a GROUP BY.",
            "SELECT id FROM fz WHERE EXISTS (SELECT GROUPING(fz.id) FROM g)");
        assertAnswer(
            "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(*) FROM g)");
        assertAnswer(
            "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT AVG(g.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, position 24",
            "SELECT id FROM fz WHERE EXISTS (SELECT AVG(fz.id + g.id) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Window function [SUM(FZ.ID) OVER ()] contains a correlation.",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(fz.id) OVER () FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | Window function [AVG(FZ.ID) OVER ()] contains a correlation.",
            "SELECT id FROM fz WHERE EXISTS (SELECT AVG(fz.id) OVER () FROM g)");
        assertEngineAnswer(
            "REFUSED SQL compilation error: | Unknown functions TO_GEOGRAPHY, ST_COLLECT.",
            "SELECT id FROM fz WHERE EXISTS (SELECT ST_COLLECT(TO_GEOGRAPHY(fz.s)) FROM g)");
        assertEngineAnswer(
            "REFUSED SQL compilation error: error line 1 at position 39 | Invalid argument types for function "
                + "'VECTOR_AVG': (VARIANT)",
            "SELECT id FROM fz WHERE EXISTS (SELECT VECTOR_AVG(fz.va) FROM g)");
        assertAnswer(
            "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT COUNT(1) FROM g)");
        assertAnswer(
            "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT SUM(1) FROM g)");
        assertAnswer(
            "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT AVG(1) FROM g)");
        assertAnswer(
            "REFUSED SQL compilation error: | syntax error line 1 at position 57 unexpected '('.",
            "SELECT id FROM fz WHERE EXISTS (SELECT MAX(fz.id) FILTER (WHERE fz.b) FROM g)");
    }
}
