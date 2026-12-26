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
 * An EXISTS or IN whose query tests an outer value for NULL is refused in a JOIN's ON, a SET value and a DML's NULL
 * test as in a select list, and one over a QUALIFY query inside a conditional aggregate, but not where no row is read.
 */
public class MembershipInConditionPlacesTest extends MeasuredCellsTestSupport {

    @Test
    public void nullTestsInJoinConditions() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT, f FLOAT, d DATE, val INT)");
        engine.execute("INSERT INTO i VALUES (1, 1.0, '2020-01-01', 10), (2, 2.0, '2020-01-02', 20), (2, 2.5, "
                     + "'2020-01-03', 21), (NULL, NULL, NULL, 30), (3, 3.0, '2020-01-05', NULL)");
        assertCells(new String[][] {
            {"SELECT id, CASE WHEN EXISTS (SELECT 1 FROM i WHERE o.k IS NULL) THEN 'y' ELSE 'n' END FROM "
                + "o ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 21"},
            {"SELECT o.id FROM o JOIN nn ON nn.k = 1 AND EXISTS (SELECT 1 FROM i WHERE o.k IS NULL) ORDER "
                + "BY o.id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 43"},
            {"SELECT o.id FROM o JOIN nn ON nn.k = 1 AND o.k IN (SELECT k FROM i WHERE o.k IS NULL) ORDER "
                + "BY o.id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 51"},
            {"SELECT o.id, nn.k FROM o LEFT JOIN nn ON nn.k = 1 AND EXISTS (SELECT 1 FROM i WHERE o.k IS "
                + "NULL) ORDER BY o.id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 54"},
            {"SELECT o.id FROM o JOIN nn ON nn.k = 1 AND EXISTS (SELECT 1 FROM i WHERE i.k = o.k) ORDER "
                + "BY o.id",
                "1 ;; 2 ;; 4", ENGINE_ONLY},
        });
    }

    @Test
    public void nullTestsInDml() {
        engine.execute("CREATE OR REPLACE TABLE o (id INT, k INT)");
        engine.execute("INSERT INTO o VALUES (1, 1), (2, 2), (3, NULL), (4, 2), (5, 5)");
        engine.execute("CREATE OR REPLACE TABLE i (k INT, f FLOAT, d DATE, val INT)");
        engine.execute("INSERT INTO i VALUES (1, 1.0, '2020-01-01', 10), (2, 2.0, '2020-01-02', 20), (2, 2.5, "
                     + "'2020-01-03', 21), (NULL, NULL, NULL, 30), (3, 3.0, '2020-01-05', NULL)");
        engine.execute("CREATE OR REPLACE TABLE t AS SELECT id, k, NULL::BOOLEAN AS b, NULL::VARCHAR AS s FROM o");
        assertCells(new String[][] {
            {"UPDATE t SET b = k IN (SELECT k FROM i WHERE t.k IS NULL)",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 23"},
            {"UPDATE t SET s = CASE WHEN EXISTS (SELECT 1 FROM i WHERE t.k IS NULL) THEN 'y' END",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 27"},
            {"DELETE FROM t WHERE (k IN (SELECT k FROM i WHERE t.k IS NULL)) IS NULL",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 27"},
            {"SELECT COUNT(*), COUNT(b), COUNT(s) FROM t", "5|0|0"},
        });
    }

    @Test
    public void qualifyInsideAnAggregate() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        assertCells(new String[][] {
            {"SELECT id, COUNT_IF(k IN (SELECT k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0)) "
                + "FROM p GROUP BY id ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 26"},
            {"SELECT SUM(IFF(k IN (SELECT k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0), 1, 0)) "
                + "FROM p",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 21"},
            {"SELECT MAX(k IN (SELECT k FROM nn QUALIFY ROW_NUMBER() OVER (ORDER BY k) > 0)) FROM p", "true"},
        });
    }

    @Test
    public void aQueryOfNoRowsIsSpared() {
        engine.execute("CREATE OR REPLACE TABLE p (id INT, k INT)");
        engine.execute("INSERT INTO p VALUES (1, 0), (2, 1), (3, 2), (4, 3), (5, NULL)");
        engine.execute("CREATE OR REPLACE TABLE nn (k INT)");
        engine.execute("INSERT INTO nn VALUES (1), (2)");
        assertCells(new String[][] {
            {"SELECT (SELECT COUNT(*) FROM nn WHERE nn.k IN (SELECT k FROM nn QUALIFY ROW_NUMBER() OVER "
                + "(ORDER BY k) > 0)) FROM p WHERE 1 = 0",
                ""},
            {"SELECT (SELECT COUNT(*) FROM nn WHERE nn.k IN (SELECT k FROM nn QUALIFY ROW_NUMBER() OVER "
                + "(ORDER BY k) > 0)) FROM p",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line "
                    + "1, position 47"},
        });
    }
}
