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
 * A name a FROM VALUES row cannot resolve is an invalid identifier refused at the name's own position, in a bare
 * list, a parenthesised one, a CTE, a subquery and over several lines alike (live-verified).
 */
public class ValuesRowIdentifierPositionTest extends MeasuredCellsTestSupport {

    @Test
    public void aBareListNamesThePlace() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 27 | invalid identifier 'T'",
            "SELECT * FROM VALUES (1), (t)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 27 | invalid identifier 'T.A'",
            "SELECT * FROM VALUES (1), (t.a)");
        assertAnswer("REFUSED SQL compilation error: error line 2 at position 2 | invalid identifier 'T'",
            "SELECT * FROM VALUES (1),\n (t)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 33 | invalid identifier 'T'",
            "SELECT * FROM VALUES (1, 2), (3, t + 1)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 22 | invalid identifier 'T'",
            "SELECT * FROM VALUES (t)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 33 | invalid identifier 'ZZ'",
            "SELECT * FROM VALUES (1), (UPPER(zz))");
    }

    @Test
    public void aNestedListNamesThePlaceInTheStatement() {
        engine.execute("CREATE OR REPLACE TABLE fy (id INT, b INT)");
        engine.execute("INSERT INTO fy VALUES (1, 1), (2, 2)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 28 | invalid identifier 'T'",
            "SELECT * FROM (VALUES (1), (t))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 38 | invalid identifier 'ZZ'",
            "WITH c AS (SELECT * FROM VALUES (1), (zz)) SELECT * FROM c");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 63 | invalid identifier 'ZZ'",
            "SELECT * FROM fy WHERE id IN (SELECT column1 FROM VALUES (1), (zz))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 46 | invalid identifier 'ZZ'",
            "SELECT (SELECT MAX(column1) FROM VALUES (1), (zz)) FROM fy");
        assertAnswer("REFUSED SQL compilation error: error line 2 at position 6 | invalid identifier 'ZZ'",
            "SELECT * FROM fy JOIN (SELECT * FROM VALUES (1, 2),\n  (3, zz + 1)) v ON v.column1 = fy.id");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 56 | invalid identifier 'ZZ'",
            "CREATE OR REPLACE VIEW vv AS SELECT * FROM VALUES (1), (zz)");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 48 | invalid identifier 'ZZ'",
            "INSERT INTO fy SELECT * FROM VALUES (1, 2), (3, zz)");
    }
}
