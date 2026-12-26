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
 * A key that names a relation's column over a join sorts and groups under that column's own collation, though another
 * relation of the join declares one on a column of the same name: over en-ci lc.b beside lp.b, y.b sorts by code
 * point and x.b by the collation, written by name, by alias or by position.
 */
public class JoinedKeyCollationTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE lc (a INT, b VARCHAR COLLATE 'en-ci', v VARIANT)");
        engine.execute("INSERT INTO lc SELECT 1, 'b', 10 UNION ALL SELECT 1, 'A', 9 UNION ALL SELECT 1, 'a', 9 "
            + "UNION ALL SELECT 1, 'B', 9");
        engine.execute("CREATE TABLE lp (a INT, b VARCHAR, v VARCHAR)");
        engine.execute("INSERT INTO lp VALUES (1, 'b', '10'), (1, 'A', '9'), (1, 'a', '9'), (1, 'B', '9')");
    }

    @Test
    public void anUncollatedKeySortsByCodePoint() {
        assertCells(new String[][] {
            {"SELECT y.b FROM lc x JOIN lp y ON x.a = y.a AND x.b = 'b' ORDER BY y.b",
                "A ;; A ;; B ;; B ;; a ;; a ;; b ;; b"},
            {"SELECT y.b yy FROM lc x JOIN lp y ON x.a = y.a AND x.b = 'b' ORDER BY yy",
                "A ;; A ;; B ;; B ;; a ;; a ;; b ;; b"},
            {"SELECT y.b FROM lc x JOIN lp y ON x.a = y.a AND x.b = 'b' ORDER BY 1",
                "A ;; A ;; B ;; B ;; a ;; a ;; b ;; b"},
            {"SELECT DISTINCT y.b FROM lc x JOIN lp y ON x.a = y.a ORDER BY 1",
                "A ;; B ;; a ;; b"},
            {"SELECT y.b FROM lc x JOIN lp y ON x.a = y.a GROUP BY y.b ORDER BY 1",
                "A ;; B ;; a ;; b"},
            {"SELECT y.b FROM lc x JOIN lp y ON x.a = y.a GROUP BY ALL ORDER BY ALL",
                "A ;; B ;; a ;; b", ENGINE_ONLY},
            {"SELECT y.b, ROW_NUMBER() OVER (ORDER BY y.b) FROM lc x JOIN lp y ON x.a = y.a AND x.b = 'b' "
                + "ORDER BY y.b, 2",
                "A|1 ;; A|2 ;; B|3 ;; B|4 ;; a|5 ;; a|6 ;; b|7 ;; b|8", ENGINE_ONLY},
        });
    }

    /** Rows equal under the collation stand in no order of their own, so they are read alike. */
    @Test
    public void aCollatedKeySortsUnderItsCollation() {
        assertCells(new String[][] {
            {"SELECT UPPER(b) FROM (SELECT x.b FROM lp y JOIN lc x ON x.a = y.a AND y.b = 'b' ORDER BY x.b "
                + "LIMIT 2)",
                "A ;; A"},
            {"SELECT UPPER(x.b), COUNT(*) FROM lp y JOIN lc x ON x.a = y.a GROUP BY x.b ORDER BY x.b",
                "A|8 ;; B|8", ENGINE_ONLY},
        });
    }

    @Test
    public void aVariantKeySortsAsAVariantBesideATextOfItsName() {
        assertCells(new String[][] {
            {"SELECT DISTINCT y.v FROM lc x JOIN lp y ON x.a = y.a ORDER BY y.v",
                "10 ;; 9", ENGINE_ONLY},
            {"SELECT DISTINCT x.v FROM lp y JOIN lc x ON x.a = y.a ORDER BY x.v",
                "9 ;; 10", ENGINE_ONLY},
        });
    }
}
