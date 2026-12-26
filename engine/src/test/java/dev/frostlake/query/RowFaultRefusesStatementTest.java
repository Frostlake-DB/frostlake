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
 * A value a row's predicate, key or condition cannot compute refuses the statement, wherever it is read: no row is left out
 * of the answer for it.
 */
public class RowFaultRefusesStatementTest extends MeasuredCellsTestSupport {

    @Test
    public void noClauseLeavesTheRowOut() {
        engine.execute("CREATE TABLE a (x INT, s VARCHAR)");
        engine.execute("INSERT INTO a VALUES (0, 'q'), (1, '1'), (2, '2')");
        engine.execute("CREATE TABLE b (y INT)");
        engine.execute("INSERT INTO b VALUES (10), (5)");
        assertCells(new String[][] {
            {"SELECT a FROM VALUES (1), (2), (3) t(a) QUALIFY 10 / (ROW_NUMBER() OVER (ORDER BY a) - 1) > 1",
                "REFUSED Division by zero"},
            {"SELECT x FROM a QUALIFY MAX(s::INT) OVER () > 0",
                "REFUSED Numeric value 'q' is not recognized"},
            {"SELECT x, 10 / x AS z FROM a QUALIFY ROW_NUMBER() OVER (ORDER BY x) >= z",
                "REFUSED Division by zero"},
            {"SELECT x FROM a QUALIFY ROW_NUMBER() OVER (ORDER BY x) > 0 AND (SELECT y FROM b) = 5",
                "REFUSED Single-row subquery returns more than one row."},
            {"SELECT x FROM a WHERE 10 / x > 1",
                "REFUSED Division by zero"},
            {"SELECT 10 / x AS z FROM a WHERE z > 1",
                "REFUSED Division by zero"},
            {"SELECT t1.x FROM a t1 JOIN a t2 ON t1.x = t2.x WHERE t1.s::INT > 0",
                "REFUSED Numeric value 'q' is not recognized"},
            {"SELECT x, COUNT(*) FROM a GROUP BY x HAVING 10 / x > 1",
                "REFUSED Division by zero"},
            {"SELECT x, 10 / x AS z FROM a GROUP BY x HAVING z > 1",
                "REFUSED Division by zero"},
            {"SELECT a.x FROM a JOIN b ON 10 / a.x = b.y",
                "REFUSED Division by zero"},
            {"SELECT a.x FROM a LEFT JOIN b ON a.s::INT = b.y",
                "REFUSED Numeric value 'q' is not recognized"},
            {"SELECT 10 / a.x AS z FROM a JOIN b ON z = b.y",
                "REFUSED Division by zero"},
            {"SELECT a.s::INT AS z FROM a LEFT JOIN b ON z = b.y",
                "REFUSED Numeric value 'q' is not recognized"},
            {"SELECT 10 / NULLIF(a.x, 0) AS z FROM a JOIN b ON z = b.y ORDER BY 1",
                "5.000000 ;; 10.000000"},
            {"SELECT x FROM a ORDER BY 10 / x",
                "REFUSED Division by zero"},
            {"SELECT x, ROW_NUMBER() OVER (PARTITION BY s::INT ORDER BY x) FROM a",
                "REFUSED Numeric value 'q' is not recognized"},
            {"SELECT x FROM a WHERE x <> 0 AND 10 / x > 1 ORDER BY x",
                "1 ;; 2"}
        });
    }
}
