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
 * An infinity or a NaN in a FLOAT frame that moves along its partition: a frame holding one answers what IEEE
 * arithmetic answers over it, and the frames after it has left answer the finite rows' value again rather than
 * NaN. KURTOSIS over infinities is NaN, as SKEW's is.
 */
public class SlidingFrameNonFiniteTest extends MeasuredCellsTestSupport {

    private void createTable() {
        engine.execute("CREATE OR REPLACE TABLE w (i INT, f FLOAT)");
        engine.execute("""
            INSERT INTO w VALUES (1, 1.0), (2, 'inf'::FLOAT), (3, 2.0), (4, 3.0), (5, '-inf'::FLOAT), (6, 4.0),
              (7, 'nan'::FLOAT), (8, 5.0), (9, 6.0), (10, 7.0)""");
    }

    @Test
    public void infinityStaysInfiniteOnEveryRowOfACurrentRowFrame() {
        engine.execute("CREATE OR REPLACE TABLE t (f FLOAT, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1.0, '5e308'), (2.0, '1')");
        assertCells(new String[][] {
            {"SELECT SUM('2e308') OVER (ORDER BY f ROWS BETWEEN CURRENT ROW AND CURRENT ROW) FROM t",
                "Infinity ;; Infinity"},
        });
    }

    @Test
    public void sumsAndAveragesRecoverOnceTheInfinityLeaves() {
        createTable();
        assertCells(new String[][] {
            {"SELECT SUM(f) OVER (ORDER BY i ROWS BETWEEN CURRENT ROW AND CURRENT ROW) FROM w ORDER BY i",
                "1.0 ;; Infinity ;; 2.0 ;; 3.0 ;; -Infinity ;; 4.0 ;; NaN ;; 5.0 ;; 6.0 ;; 7.0"},
            {"SELECT SUM(f) OVER (ORDER BY i ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM w ORDER BY i",
                "1.0 ;; Infinity ;; Infinity ;; 5.0 ;; -Infinity ;; -Infinity ;; NaN ;; NaN ;; 11.0 ;; 13.0"},
            {"SELECT AVG(f) OVER (ORDER BY i ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM w ORDER BY i",
                "1.0 ;; Infinity ;; Infinity ;; 2.5 ;; -Infinity ;; -Infinity ;; NaN ;; NaN ;; 5.5 ;; 6.5"},
            {"SELECT SUM(f) OVER (ORDER BY i ROWS BETWEEN 1 FOLLOWING AND 2 FOLLOWING) FROM w ORDER BY i",
                "Infinity ;; 5.0 ;; -Infinity ;; -Infinity ;; NaN ;; NaN ;; 11.0 ;; 13.0 ;; 7.0 ;; null"},
            {"SELECT SUM(f) OVER (ORDER BY i ROWS BETWEEN 2 PRECEDING AND 1 FOLLOWING) FROM w ORDER BY i",
                "Infinity ;; Infinity ;; Infinity ;; NaN ;; -Infinity ;; NaN ;; NaN ;; NaN ;; NaN ;; 18.0"},
            {"SELECT SUM('2e308') OVER (ORDER BY i ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM w ORDER BY i",
                "Infinity ;; Infinity ;; Infinity ;; Infinity ;; Infinity ;; Infinity ;; Infinity ;; Infinity"
                    + " ;; Infinity ;; Infinity"},
        });
    }

    @Test
    public void variancesRecoverOnceTheInfinityLeaves() {
        createTable();
        assertCells(new String[][] {
            {"SELECT VAR_POP(f) OVER (ORDER BY i ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM w ORDER BY i",
                "0.0 ;; NaN ;; NaN ;; 0.25 ;; NaN ;; NaN ;; NaN ;; NaN ;; 0.25 ;; 0.25"},
            {"SELECT VARIANCE(f) OVER (ORDER BY i ROWS BETWEEN 2 PRECEDING AND CURRENT ROW) FROM w ORDER BY i",
                "null ;; NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; 1.0"},
            {"SELECT VAR_SAMP(f) OVER (ORDER BY i ROWS BETWEEN CURRENT ROW AND 2 FOLLOWING) FROM w ORDER BY i",
                "NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; NaN ;; 1.0 ;; 0.5 ;; null"},
        });
    }

    @Test
    public void kurtosisOverInfinitiesIsNan() {
        engine.execute("CREATE OR REPLACE TABLE t (f FLOAT, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1.0, '5e308'), (2.0, '1'), (3.0, '2'), (4.0, '3')");
        assertCells(new String[][] {
            {"SELECT KURTOSIS('2e308') FROM t", "NaN"},
            {"SELECT SKEW('2e308') FROM t", "NaN"},
        });
    }

    @Test
    public void kurtosisAndSkewAreNanWhenAPowerSumOverflows() {
        createTable();
        assertCells(new String[][] {
            {"SELECT KURTOSIS(f), SKEW(f) FROM w WHERE i NOT IN (5, 7)", "NaN|NaN"},
            {"""
                SELECT KURTOSIS(x), SKEW(x) FROM (SELECT '1e200'::FLOAT x UNION ALL SELECT 1 UNION ALL SELECT 2
                UNION ALL SELECT 3)""", "NaN|NaN"},
            {"""
                SELECT KURTOSIS(x), SKEW(x) FROM (SELECT '1e80'::FLOAT x UNION ALL SELECT 1 UNION ALL SELECT 2
                UNION ALL SELECT 3)""", "NaN|2.0"},
            {"""
                SELECT KURTOSIS(x), SKEW(x) FROM (SELECT '1e154'::FLOAT x UNION ALL SELECT 1 UNION ALL SELECT 2
                UNION ALL SELECT 3)""", "NaN|NaN"},
            {"""
                SELECT KURTOSIS(x), SKEW(x) FROM (SELECT 'nan'::FLOAT x UNION ALL SELECT 1 UNION ALL SELECT 2
                UNION ALL SELECT 3)""", "NaN|NaN"},
        });
    }
}
