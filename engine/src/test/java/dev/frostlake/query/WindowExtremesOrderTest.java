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
 * MIN and MAX with an OVER clause order their values as the grouped calls do, whatever the frame: a VARIANT in the
 * VARIANT order, a zoned timestamp by its moment, an interval by its span, a text under its collation.
 */
public class WindowExtremesOrderTest extends MeasuredCellsTestSupport {

    @Test
    public void everyTypeOrdersByItsValue() {
        assertCells(new String[][] {
            {"SELECT MAX(v) OVER () AS m FROM (SELECT PARSE_JSON('9') AS v UNION ALL SELECT PARSE_JSON('10'))",
                "10 ;; 10"},
            {"SELECT (MAX(v) OVER ())::VARCHAR AS m FROM (SELECT '2024-01-01 10:00 +05:00'::TIMESTAMP_TZ AS "
                    + "v UNION ALL SELECT '2024-01-01 06:00 +00:00'::TIMESTAMP_TZ)",
                "2024-01-01 06:00:00.000 Z ;; 2024-01-01 06:00:00.000 Z"},
            {"SELECT (MAX(v) OVER ())::VARCHAR FROM (SELECT INTERVAL '25' HOUR AS v UNION ALL SELECT "
                    + "INTERVAL '3' HOUR)",
                "+25 ;; +25",
                ENGINE_ONLY},
            {"SELECT MAX(v) OVER (), MIN(v) OVER () FROM (SELECT PARSE_JSON('null') AS v UNION ALL SELECT "
                    + "PARSE_JSON('\"b\"') UNION ALL SELECT 5::VARIANT)",
                "null|5 ;; null|5 ;; null|5"},
            {"SELECT MAX(v), MIN(v) FROM (SELECT PARSE_JSON('null') AS v UNION ALL SELECT "
                    + "PARSE_JSON('\"b\"') UNION ALL SELECT 5::VARIANT)",
                "null|5"}
        });
    }

    @Test
    public void aCollatedTextOrdersUnderItsCollationInEveryFrame() {
        engine.execute("CREATE TABLE c (c VARCHAR COLLATE 'en-ci', n INT, g INT)");
        engine.execute("INSERT INTO c VALUES ('b', 1, 1), ('B', 2, 1), ('a', 3, 1), ('C', 4, 2), ('A', 5, 2), (NULL, 6, 2)");
        assertCells(new String[][] {
            {"SELECT g, MIN(c), MAX(c), COUNT(DISTINCT c), COUNT(DISTINCT c, g) FROM c GROUP BY g ORDER BY g",
                "1|a|b|2|2 ;; 2|A|C|2|2"},
            {"SELECT DISTINCT g, MIN(c) OVER (PARTITION BY g), MAX(c) OVER (PARTITION BY g), COUNT(DISTINCT "
                    + "c) OVER (PARTITION BY g), COUNT(DISTINCT c, g) OVER (PARTITION BY g) FROM c ORDER BY g",
                "1|a|b|2|2 ;; 2|A|C|2|2"},
            {"SELECT n, MIN(c) OVER (ORDER BY n ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING), MAX(c) OVER "
                    + "(ORDER BY n RANGE BETWEEN 1 PRECEDING AND CURRENT ROW), MAX(c) OVER (ORDER BY n ROWS BETWEEN "
                    + "CURRENT ROW AND UNBOUNDED FOLLOWING), MIN(c) OVER (ORDER BY n) FROM c ORDER BY n",
                "1|b|b|C|b ;; 2|a|b|C|b ;; 3|a|B|C|a ;; 4|a|C|C|a ;; 5|A|C|A|a ;; 6|A|A|null|a"},
            {"SELECT n FROM c QUALIFY c = MIN(c) OVER () ORDER BY n",
                "3 ;; 5"},
            {"SELECT MIN(v) OVER (), MIN(v COLLATE 'en-ci') OVER () FROM VALUES ('a'), ('B') t(v)",
                "B|a ;; B|a"},
            {"SELECT g, MIN(MIN(c)) OVER (), MAX(MAX(c)) OVER (), COUNT(DISTINCT MIN(c)) OVER () FROM c "
                    + "GROUP BY g ORDER BY g",
                "1|a|C|1 ;; 2|a|C|1"},
            {"SELECT x.g, MIN(MAX(x.c)) OVER () FROM c x JOIN c y ON x.n = y.n GROUP BY x.g ORDER BY 1",
                "1|b ;; 2|b"}
        });
    }

    @Test
    public void aDistinctCollectionFoldsWhatTheCollationCallsEqual() {
        engine.execute("CREATE TABLE c (c VARCHAR COLLATE 'en-ci', n INT, g INT)");
        engine.execute("INSERT INTO c VALUES ('b', 1, 1), ('B', 2, 1), ('a', 3, 1), ('C', 4, 2), ('A', 5, 2), (NULL, 6, 2)");
        assertCells(new String[][] {
            {"SELECT LISTAGG(DISTINCT c, ',') FROM c WHERE g = 1",
                "B,a"},
            {"SELECT DISTINCT LISTAGG(DISTINCT c, ',') OVER (PARTITION BY g) FROM c WHERE g = 1",
                "B,a"},
            {"SELECT DISTINCT ARRAY_SIZE(ARRAY_AGG(DISTINCT c) OVER (PARTITION BY g)) FROM c",
                "2"}
        });
    }
}
