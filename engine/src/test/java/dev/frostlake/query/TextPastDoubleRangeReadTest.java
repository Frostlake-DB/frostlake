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
 * A column's text past the double's range is no number where an aggregate, a window aggregate, RATIO_TO_REPORT,
 * GREATEST, LEAST or a set operation reads it as a FLOAT: "Numeric value '5e308' is not recognized". A text the
 * plan folds to a constant reads as the infinity of its sign instead, and so does a set operation's column whose
 * every arm projects the same such text (live-verified).
 */
public class TextPastDoubleRangeReadTest extends MeasuredCellsTestSupport {

    private static final String REFUSED_5E308 = "REFUSED Numeric value '5e308' is not recognized";
    private static final String REFUSED_2E308 = "REFUSED Numeric value '2e308' is not recognized";

    private void createTable() {
        engine.execute("CREATE OR REPLACE TABLE t (f FLOAT, s VARCHAR)");
        engine.execute("INSERT INTO t VALUES (1.0, '5e308'), (2.0, '1')");
    }

    @Test
    public void aggregatesRefuseColumnText() {
        createTable();
        assertCells(new String[][] {
            {"SELECT SUM(s) FROM t", REFUSED_5E308},
            {"SELECT AVG(s) FROM t", REFUSED_5E308},
            {"SELECT SUM(DISTINCT s) FROM t", REFUSED_5E308},
            {"SELECT SUM(s) FROM t WHERE f = 1", REFUSED_5E308},
            {"SELECT VARIANCE(s) FROM t", REFUSED_5E308},
            {"SELECT VAR_POP(s) FROM t", REFUSED_5E308},
            {"SELECT STDDEV(s) FROM t", REFUSED_5E308},
            {"SELECT COVAR_POP(f, s) FROM t", REFUSED_5E308},
            {"SELECT CORR(f, s) FROM t", REFUSED_5E308},
            {"SELECT MEDIAN(s) FROM t", REFUSED_5E308},
            {"SELECT AVG(s::VARIANT) FROM t", "REFUSED Failed to cast variant value \"5e308\" to REAL"},
        });
    }

    @Test
    public void windowsAndOrderingsRefuseColumnText() {
        createTable();
        assertCells(new String[][] {
            {"SELECT SUM(s) OVER () FROM t", REFUSED_5E308},
            {"SELECT AVG(s) OVER () FROM t", REFUSED_5E308},
            {"SELECT AVG(s) OVER (ORDER BY f) FROM t", REFUSED_5E308},
            {"SELECT SUM(s) OVER (PARTITION BY f) FROM t ORDER BY 1", REFUSED_5E308},
            {"SELECT SUM(s) OVER (ORDER BY f ROWS BETWEEN CURRENT ROW AND CURRENT ROW) FROM t ORDER BY 1",
                REFUSED_5E308},
            {"SELECT RATIO_TO_REPORT(s) OVER () FROM t", REFUSED_5E308},
            {"SELECT GREATEST(f, s) FROM t ORDER BY 1", REFUSED_5E308},
            {"SELECT GREATEST(s, f) FROM t ORDER BY 1", REFUSED_5E308},
            {"SELECT LEAST(f, s) FROM t ORDER BY 1", REFUSED_5E308},
            {"SELECT LEAST(f, s, 3::FLOAT) FROM t ORDER BY 1", REFUSED_5E308},
        });
    }

    @Test
    public void setOperationsRefuseColumnText() {
        createTable();
        assertCells(new String[][] {
            {"SELECT f FROM t UNION ALL SELECT s FROM t", REFUSED_5E308},
            {"SELECT f FROM t UNION SELECT s FROM t", REFUSED_5E308},
            {"SELECT s FROM t UNION ALL SELECT f FROM t", REFUSED_5E308},
            {"SELECT 1.5::FLOAT UNION ALL SELECT s FROM t", REFUSED_5E308},
            {"SELECT f FROM t INTERSECT SELECT s FROM t", REFUSED_5E308},
            {"SELECT f FROM t EXCEPT SELECT s FROM t", REFUSED_5E308},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x UNION ALL SELECT '1')", REFUSED_2E308},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x UNION ALL SELECT '2E308')", REFUSED_2E308},
            {"SELECT SUM(x) FROM (SELECT '2e308' x UNION ALL SELECT '1')", REFUSED_2E308},
            {"SELECT SUM(x) FROM (SELECT '2e308' x FROM t UNION ALL SELECT '1' FROM t)", REFUSED_2E308},
        });
    }

    @Test
    public void foldedTextReadsAsInfinity() {
        createTable();
        assertCells(new String[][] {
            {"SELECT SUM('2e308') FROM t", "Infinity"},
            {"SELECT AVG('2e308') FROM t", "Infinity"},
            {"SELECT VARIANCE('2e308') FROM t", "NaN"},
            {"SELECT SUM(x) FROM (SELECT '2e308' x)", "Infinity"},
            {"SELECT SUM(x) FROM (SELECT '2e308' x FROM t)", "Infinity"},
            {"SELECT SUM('2e308') OVER () FROM t", "Infinity ;; Infinity"},
            {"SELECT AVG('2e308') OVER (ORDER BY f) FROM t", "Infinity ;; Infinity"},
            {"SELECT AVG(UPPER('2e308')) OVER () FROM t", "Infinity ;; Infinity"},
            {"SELECT RATIO_TO_REPORT('2e308') OVER () FROM t", "NaN ;; NaN"},
            {"SELECT GREATEST(f, '2e308') FROM t ORDER BY 1", "Infinity ;; Infinity"},
            {"SELECT GREATEST(UPPER('2e308'), f) FROM t ORDER BY 1", "Infinity ;; Infinity"},
            {"SELECT DIV0(f, '2e308') FROM t ORDER BY 1", "0.0 ;; 0.0"},
            {"SELECT 1.5::FLOAT UNION ALL SELECT '2e308'", "1.5 ;; Infinity"},
            {"SELECT '2e308' UNION ALL SELECT f FROM t", "Infinity ;; 1.0 ;; 2.0"},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x UNION SELECT '2e308')", "Infinity"},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x UNION ALL SELECT '2e308')", "Infinity ;; Infinity"},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x INTERSECT SELECT '2e308')", "Infinity"},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x EXCEPT SELECT '1')", "Infinity"},
            {"SELECT TO_DOUBLE(x) FROM (SELECT '2e308' AS x UNION SELECT '2e308')", "Infinity"},
            {"SELECT x::FLOAT FROM (SELECT '2e308' AS x FROM t UNION ALL SELECT '2e308')",
                "Infinity ;; Infinity ;; Infinity"},
            {"SELECT SUM(x) FROM (SELECT '2e308' x UNION ALL SELECT '2e308')", "Infinity"},
        });
    }

    @Test
    public void medianNamesTextPastWholeRangeUnrecognized() {
        engine.execute("CREATE OR REPLACE TABLE m (s VARCHAR, k INT)");
        engine.execute("INSERT INTO m VALUES ('1', 0), ('9223372036854775807', 1), ('9223372036854775808', 2), "
            + "('1e100', 3), (' 9300000000 ', 4), ('1e10', 5)");
        assertCells(new String[][] {
            {"SELECT MEDIAN(s) FROM m WHERE k IN (0, 1)",
                "REFUSED Numeric value '9223372036854775807' is out of range"},
            {"SELECT MEDIAN(s) FROM m WHERE k IN (0, 2)",
                "REFUSED Numeric value '9223372036854775808' is not recognized"},
            {"SELECT MEDIAN(s) FROM m WHERE k IN (0, 3)", "REFUSED Numeric value '1e100' is not recognized"},
            {"SELECT MEDIAN(s) FROM m WHERE k IN (0, 4)", "REFUSED Numeric value '9300000000' is out of range"},
            {"SELECT MEDIAN(s) FROM m WHERE k IN (0, 5)", "REFUSED Numeric value '1e10' is out of range"},
        });
    }
}
