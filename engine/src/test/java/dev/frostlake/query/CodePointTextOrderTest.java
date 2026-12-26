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

import dev.frostlake.values.TextOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Text with no collation orders by its code points: a character above U+FFFF comes after every one below it. */
public class CodePointTextOrderTest extends MeasuredCellsTestSupport {

    @Test
    public void everyComparisonOrdersByCodePoint() {
        assertCells(new String[][] {
            {"SELECT c FROM (SELECT 'Ａ' AS c UNION ALL SELECT '😀') ORDER BY c",
                "Ａ ;; 😀"},
            {"SELECT 'ｱ' < '😀', GREATEST('ｱ', '😀'), LEAST('ｱ', '😀'), 'ｱ' BETWEEN 'a' AND '😀', 'ｱ'::VARIANT < "
                    + "'😀'::VARIANT, ['ｱ'] < ['😀']",
                "true|😀|ｱ|true|true|true"},
            {"SELECT MIN(v), MAX(v), LISTAGG(v) WITHIN GROUP (ORDER BY v), MAX_BY(1, v), MIN_BY(v, v) FROM "
                    + "VALUES ('😀'), ('ｱ') t(v)",
                "ｱ|😀|ｱ😀|1|ｱ"},
            {"SELECT v, MIN(v) OVER (), MAX(v) OVER (), RANK() OVER (ORDER BY v) FROM VALUES ('😀'), ('ｱ') "
                    + "t(v) ORDER BY v DESC",
                "😀|ｱ|😀|2 ;; ｱ|ｱ|😀|1"},
            {"SELECT ARRAY_TO_STRING(ARRAY_SORT(['😀', 'ｱ']), ''), ARRAY_MAX(['😀', 'ｱ'])",
                "ｱ😀|😀"},
            {"SELECT a.v FROM VALUES ('ｱ'), ('b') a(v) JOIN VALUES ('😀') b(v) ON a.v < b.v AND a.v > 'c'",
                "ｱ"}
        });
    }

    @Test
    public void aClusteredTableSkipsByTheSameOrder() {
        engine.execute("CREATE TABLE t (id INT, k VARCHAR) CLUSTER BY (k)");
        engine.execute("INSERT INTO t SELECT SEQ4(), IFF(SEQ4() % 2 = 0, 'a', '😀') FROM TABLE(GENERATOR(ROWCOUNT => 4096))");
        engine.execute("INSERT INTO t SELECT SEQ4(), IFF(SEQ4() % 2 = 0, 'b', 'ｱ') FROM TABLE(GENERATOR(ROWCOUNT => 4096))");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM t WHERE k > 'ｱ'", "2048"},
            {"SELECT COUNT(*) FROM t WHERE k >= '😀'", "2048"},
            {"SELECT COUNT(*) FROM t WHERE k < '😀'", "6144"},
            {"SELECT MIN(k), MAX(k) FROM t", "a|😀"},
            {"SELECT COUNT(*) FROM t WHERE k LIKE '😀%'", "2048"}
        });
    }

    @Test
    public void unitsAndCodePointsPartOnlyAroundTheSurrogates() {
        final String[] ascending = {"", "a", "ab", "b", "\uD7FF", "\uE000", "\uFFFF", "\uD800\uDC00", "\uD800\uDC00a",
            "\uD83D\uDE00", "\uDBFF\uDFFF"};
        for (int i = 0; i < ascending.length; i++) {
            for (int j = 0; j < ascending.length; j++) {
                assertEquals(Integer.compare(i, j), Integer.signum(TextOrder.compare(ascending[i], ascending[j])),
                    i + " beside " + j);
                assertEquals(Integer.compare(i, j),
                    Integer.signum(TextOrder.compare("x" + ascending[i], "x" + ascending[j])), i + " beside " + j);
            }
        }
    }
}
