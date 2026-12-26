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
 * An alias replaces the table's name as a qualifier: over FROM lz x, LZ.B is an invalid identifier wherever a query
 * reads it - the keys of a WITHIN GROUP, a hierarchy's START WITH, its CONNECT BY and its CONNECT_BY_ROOT, and a
 * table function's arguments included.
 */
public class AliasReplacesTableNameTest extends MeasuredCellsTestSupport {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE lz (a INT, b VARCHAR, r INT)");
        engine.execute("INSERT INTO lz VALUES (1, 'x', 2), (2, 'y', 1)");
        engine.execute("CREATE TABLE hz (id INT, parent INT)");
        engine.execute("INSERT INTO hz VALUES (1, NULL), (2, 1)");
        engine.execute("CREATE FUNCTION tf(n INT) RETURNS TABLE (q INT) AS 'SELECT n + 1'");
    }

    @Test
    public void aQueryReadsNoColumnByTheReplacedName() {
        assertCells(new String[][] {
            {"SELECT lz.b FROM lz x",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'LZ.B'"},
            {"SELECT LISTAGG(x.b) WITHIN GROUP (ORDER BY lz.b) FROM lz x",
                "REFUSED SQL compilation error: error line 1 at position 43 | invalid identifier 'LZ.B'"},
        });
    }

    @Test
    public void theKeysOfAWithinGroupAreResolvedAsTheArgumentIs() {
        assertCells(new String[][] {
            {"SELECT ARRAY_AGG(x.b) WITHIN GROUP (ORDER BY x.r, lz.r + 1) FROM lz x GROUP BY x.a",
                "REFUSED SQL compilation error: error line 1 at position 50 | invalid "
                + "identifier 'LZ.R'", ENGINE_ONLY},
            {"SELECT LISTAGG(x.b) WITHIN GROUP (ORDER BY lz.r) OVER (PARTITION BY x.a) FROM lz x",
                "REFUSED SQL compilation error: error line 1 at position 43 | invalid "
                + "identifier 'LZ.R'", ENGINE_ONLY},
            {"SELECT 1 FROM lz x HAVING LISTAGG(x.b) WITHIN GROUP (ORDER BY lz.r) = 'a'",
                "REFUSED SQL compilation error: error line 1 at position 62 | invalid "
                + "identifier 'LZ.R'", ENGINE_ONLY},
            {"SELECT LISTAGG(b) WITHIN GROUP (ORDER BY nosuch) FROM lz",
                "REFUSED SQL compilation error: error line 1 at position 41 | invalid "
                + "identifier 'NOSUCH'", ENGINE_ONLY},
            {"SELECT LISTAGG(b) WITHIN GROUP (ORDER BY lz.r) FROM lz",
                "yx", ENGINE_ONLY},
            {"SELECT LISTAGG(b) WITHIN GROUP (ORDER BY r) FROM lz",
                "yx", ENGINE_ONLY},
        });
    }

    @Test
    public void aHierarchyReadsItsRelationByItsAliasAlone() {
        assertCells(new String[][] {
            {"SELECT x.id FROM hz x START WITH hz.id = 1 CONNECT BY PRIOR x.id = x.parent",
                "REFUSED SQL compilation error: error line 1 at position 33 | invalid "
                + "identifier 'HZ.ID'", ENGINE_ONLY},
            {"SELECT x.id FROM hz x START WITH x.id = 1 CONNECT BY PRIOR hz.id = x.parent",
                "REFUSED SQL compilation error: error line 1 at position 59 | invalid "
                + "identifier 'HZ.ID'", ENGINE_ONLY},
            {"SELECT x.id FROM hz x START WITH x.id = 1 CONNECT BY PRIOR id = hz.parent",
                "REFUSED SQL compilation error: error line 1 at position 64 | invalid "
                + "identifier 'HZ.PARENT'", ENGINE_ONLY},
            {"SELECT x.id FROM hz x START WITH x.id = 1 CONNECT BY PRIOR nosuch = x.parent",
                "REFUSED SQL compilation error: error line 1 at position 59 | invalid "
                + "identifier 'NOSUCH'", ENGINE_ONLY},
            {"SELECT CONNECT_BY_ROOT hz.id FROM hz x START WITH x.id = 1 CONNECT BY PRIOR x.id = x.parent",
                "REFUSED SQL compilation error: error line 1 at position 23 | invalid "
                + "identifier 'HZ.ID'", ENGINE_ONLY},
            {"SELECT x.id, CONNECT_BY_ROOT x.id, LEVEL FROM hz x START WITH x.id = 1 CONNECT BY PRIOR id = "
                + "parent",
                "1|1|1 ;; 2|1|2", ENGINE_ONLY},
        });
    }

    @Test
    public void aTableFunctionReadsTheRelationsToItsLeftByTheirAliases() {
        assertCells(new String[][] {
            {"SELECT x.a FROM lz x, LATERAL FLATTEN(INPUT => ARRAY_CONSTRUCT(lz.a))",
                "REFUSED SQL compilation error: error line 1 at position 63 | invalid "
                + "identifier 'LZ.A'", ENGINE_ONLY},
            {"SELECT x.a FROM lz x, TABLE(SPLIT_TO_TABLE(lz.b, ','))",
                "REFUSED SQL compilation error: error line 1 at position 43 | invalid "
                + "identifier 'LZ.B'", ENGINE_ONLY},
            {"SELECT x.a FROM lz x, TABLE(tf(lz.a))",
                "REFUSED SQL compilation error: error line 1 at position 31 | invalid "
                + "identifier 'LZ.A'", ENGINE_ONLY},
            {"SELECT x.a FROM lz x, TABLE(tf(nosuch.a))",
                "REFUSED SQL compilation error: error line 1 at position 31 | invalid "
                + "identifier 'NOSUCH.A'", ENGINE_ONLY},
            {"SELECT x.a FROM lz x, TABLE(FLATTEN(INPUT => ARRAY_CONSTRUCT(test_schema.lz.a)))",
                "REFUSED SQL compilation error: error line 1 at position 61 | invalid "
                + "identifier 'TEST_SCHEMA.LZ.A'", ENGINE_ONLY},
            {"SELECT x.a, q FROM lz x, TABLE(tf(x.a)) ORDER BY 1",
                "1|2 ;; 2|3", ENGINE_ONLY},
            {"SELECT lz.a, q FROM lz, TABLE(tf(test_schema.lz.a)) ORDER BY 1",
                "1|2 ;; 2|3", ENGINE_ONLY},
        });
    }

    @Test
    public void anUnpivotKeepsTheAliasOfItsRelation() {
        engine.execute("CREATE TABLE up (c VARCHAR, a INT, b INT)");
        engine.execute("INSERT INTO up VALUES ('x', 1, 2)");
        assertCells(new String[][] {
            {"SELECT x.c, val FROM up x UNPIVOT (val FOR col IN (a, b))",
                "x|1 ;; x|2"},
            {"SELECT * FROM up x UNPIVOT (val FOR col IN (a, b)) WHERE x.val > 1",
                "x|B|2", ENGINE_ONLY},
            {"SELECT up.c, val FROM up UNPIVOT (val FOR col IN (a, b))",
                "x|1 ;; x|2", ENGINE_ONLY},
            {"SELECT up.c, val FROM up x UNPIVOT (val FOR col IN (a, b))",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'UP.C'"},
            {"SELECT y.c, val FROM up x UNPIVOT (val FOR col IN (a, b)) y",
                "x|1 ;; x|2", ENGINE_ONLY},
        });
    }

    @Test
    public void aPivotReadsNothingByTheAliasOfItsRelation() {
        engine.execute("CREATE TABLE up (c VARCHAR, a INT, b INT)");
        engine.execute("INSERT INTO up VALUES ('x', 1, 2)");
        assertCells(new String[][] {
            {"SELECT x.c FROM up x PIVOT (MAX(b) FOR a IN (1)) AS p",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'X.C'"},
            {"SELECT x.c FROM up x PIVOT (MAX(b) FOR a IN (1))",
                "REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'X.C'"},
            {"SELECT c, \"1\" FROM up x PIVOT (MAX(b) FOR a IN (1))",
                "x|2", ENGINE_ONLY},
        });
    }

    @Test
    public void aSequencesNameIsNoColumnOfTheRelationToItsLeft() {
        engine.execute("CREATE SEQUENCE sq");
        assertCells(new String[][] {
            {"SELECT nextval FROM lz x, TABLE(GETNEXTVAL(test_db.test_schema.sq)) WHERE x.a = 1",
                "1", ENGINE_ONLY},
        });
    }

    @Test
    public void aHierarchyReadsItsKeysByTheAlias() {
        engine.execute("CREATE TABLE up (c VARCHAR, a INT, b INT)");
        engine.execute("INSERT INTO up VALUES ('x', 1, 2)");
        assertCells(new String[][] {
            {"SELECT x.c FROM up x START WITH x.a = 1 CONNECT BY PRIOR x.a = x.b",
                "x"},
        });
    }
}
