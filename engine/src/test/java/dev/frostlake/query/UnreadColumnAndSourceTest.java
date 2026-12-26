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
 * A column or a table function is left uncomputed only where nothing of it reaches the answer: a constant column
 * orders nothing only as a key of its own that is the same for every row, and an empty inner join empties the FROM only
 * as far as the next join that answers rows of its own.
 */
public class UnreadColumnAndSourceTest extends MeasuredCellsTestSupport {

    private static final String TWO = "(SELECT 2 x, 'a' y UNION ALL SELECT 1, 'b')";
    private static final String THREE = "(SELECT 1 x, column1 y FROM VALUES (3), (1), (2))";
    private static final String SPLIT = "TABLE(SPLIT_TO_TABLE('a,b,c', ','))";

    @BeforeEach
    public void seed() {
        engine.execute("CREATE TABLE h (k INT)");
        engine.execute("INSERT INTO h VALUES (1), (2)");
    }

    @Test
    public void armsOfDifferentConstantsAreOrdered() {
        assertCells(new String[][] {
            {"SELECT y FROM " + TWO + " ORDER BY x", "b ;; a"},
            {"SELECT y FROM " + TWO + " ORDER BY x LIMIT 1", "b"},
            {"SELECT TOP 1 y FROM " + TWO + " ORDER BY x", "b"},
            {"SELECT a.y FROM " + TWO + " a ORDER BY a.x LIMIT 1", "b"},
            {"WITH c AS " + TWO + " SELECT y FROM c ORDER BY x LIMIT 1", "b"},
            {"SELECT z.y FROM (SELECT y FROM " + TWO + " ORDER BY x LIMIT 1) z", "b"},
            {"SELECT y FROM (SELECT 1 x, 1 y UNION ALL SELECT 2, 2 UNION ALL SELECT 0, 3) GROUP BY y ORDER BY MAX(x)",
                "3 ;; 1 ;; 2"},
        });
    }

    @Test
    public void aKeyComputedFromTheConstantIsOrderedByItsValue() {
        assertCells(new String[][] {
            {"SELECT y FROM " + THREE + " ORDER BY x + y", "1 ;; 2 ;; 3"},
            {"SELECT y FROM " + THREE + " ORDER BY x * y DESC", "3 ;; 2 ;; 1"},
            {"SELECT y FROM " + THREE + " ORDER BY IFF(x IS NULL, -y, y)", "1 ;; 2 ;; 3"},
            {"SELECT y FROM " + THREE + " ORDER BY x, y", "1 ;; 2 ;; 3"},
            {"SELECT y FROM (SELECT '10' x, 5 y UNION ALL SELECT '10', 6) ORDER BY x || y DESC", "6 ;; 5"},
        });
    }

    @Test
    public void aConstantAnOuterJoinExtendsOrdersItsNulls() {
        assertCells(new String[][] {
            {"SELECT h.k FROM h LEFT JOIN (SELECT 1 x, 2 k) b ON b.k = h.k ORDER BY b.x", "2 ;; 1"},
            {"SELECT h.k FROM h LEFT JOIN (SELECT 1 x, 1 k) b ON b.k = h.k ORDER BY b.x NULLS FIRST", "2 ;; 1"},
        });
    }

    @Test
    public void aConstantReadAsAKeyAloneIsNotComputed() {
        assertAnswer("1", "SELECT y FROM (SELECT 'x'::INT AS x, 1 AS y) ORDER BY x");
    }

    @Test
    public void aRightOrFullJoinAfterAnEmptyInnerJoinReadsItsTableFunction() {
        final String empty = "SELECT COUNT(*) FROM h a JOIN h b ON 1 = 0 ";
        assertCells(new String[][] {
            {empty + "RIGHT JOIN " + SPLIT + " g ON TRUE", "3"},
            {empty + "FULL JOIN " + SPLIT + " g ON TRUE", "3"},
            {empty + "RIGHT JOIN (SELECT * FROM " + SPLIT + ") g ON TRUE", "3"},
            {empty + "FULL JOIN TABLE(GENERATOR(ROWCOUNT => 4)) g ON TRUE", "4"},
            {empty + "JOIN h c ON TRUE RIGHT JOIN " + SPLIT + " g ON TRUE", "3"},
            {empty + "RIGHT JOIN h c ON TRUE, " + SPLIT + " g", "6"},
            {empty + "LEFT JOIN " + SPLIT + " g ON TRUE", "0"},
            {empty + "JOIN " + SPLIT + " g ON TRUE", "0"},
            {"SELECT COUNT(*) FROM h a RIGHT JOIN " + SPLIT + " g ON TRUE JOIN h b ON 1 = 0", "0"},
            {"SELECT COUNT(*) FROM h a RIGHT JOIN " + SPLIT + " g ON TRUE WHERE 1 = 0", "0"},
        });
    }
}
