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
 * An UNPIVOT written straight after a PIVOT unpivots the pivoted relation, in a query of its own; a materialized view
 * may not hold the two. A materialized view whose star reads an UNPIVOT compiles before its hidden partition column
 * refuses it.
 */
public class UnpivotAfterPivotTest extends MeasuredCellsTestSupport {

    private void setUpTables() {
        engine.execute("CREATE OR REPLACE TABLE uaps (c VARCHAR, a INT, b INT)");
        engine.execute("INSERT INTO uaps VALUES ('x', 1, 2), ('x', 2, 5), ('y', 1, 7)");
    }

    @Test
    public void theUnpivotReadsThePivotedColumns() {
        setUpTables();
        final String pivot = "FROM uaps PIVOT (SUM(b) FOR a IN (1, 2)) ";
        assertAnswer("x|1|2 ;; x|2|5 ;; y|1|7",
            "SELECT * " + pivot + "UNPIVOT (v FOR n IN (\"1\", \"2\")) ORDER BY 1, 2");
        assertAnswer("x|1|2 ;; x|2|5 ;; y|1|7 ;; y|2|null",
            "SELECT * " + pivot + "UNPIVOT INCLUDE NULLS (v FOR n IN (\"1\", \"2\")) ORDER BY 1, 2");
        assertEngineAnswer("x|5 ;; y|7",
            "SELECT p.c, p.v " + pivot + "UNPIVOT (v FOR n IN (\"1\", \"2\")) p WHERE v > 2 ORDER BY 1, 2");
        assertEngineAnswer("x|1|2 ;; x|2|5 ;; y|1|7",
            "SELECT * FROM uaps PIVOT (SUM(b) FOR a IN (ANY)) UNPIVOT (v FOR n IN (\"1\", \"2\")) ORDER BY 1, 2");
        assertEngineAnswer("x|2|x ;; x|5|x", "SELECT p.c, v, k " + pivot
            + "UNPIVOT (v FOR n IN (\"1\", \"2\")) p JOIN (SELECT 'x' k) z ON z.k = p.c ORDER BY 2");
        // Alone after a PIVOT, UNPIVOT is the name of the pivoted relation.
        assertAnswer("x|2|5 ;; y|7|null", "SELECT unpivot.* " + pivot + "unpivot (k, l, m) ORDER BY 1");
    }

    @Test
    public void aViewMayHoldTheTwoAndAMaterializedViewMayNot() {
        setUpTables();
        engine.execute("CREATE OR REPLACE VIEW uapv AS SELECT * FROM uaps PIVOT (SUM(b) FOR a IN (1, 2)) "
            + "UNPIVOT (v FOR n IN (\"1\", \"2\"))");
        assertEngineAnswer("x|1|2 ;; x|2|5 ;; y|1|7", "SELECT * FROM uapv ORDER BY 1, 2");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 25 | Invalid materialized view "
                + "definition. Aggregation/Distinct inside an unpivot.",
            "CREATE MATERIALIZED VIEW uapm AS SELECT * FROM uaps PIVOT (SUM(b) FOR a IN (1, 2)) "
                + "UNPIVOT (v FOR n IN (\"1\", \"2\"))");
    }

    @Test
    public void aColumnTheRelationDoesNotHaveIsRefusedWhereTheListNamesIt() {
        setUpTables();
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 73 | invalid identifier 'ZZ'",
            "CREATE MATERIALIZED VIEW um AS SELECT * FROM uaps UNPIVOT(v FOR n IN (a, zz))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 43 | invalid identifier 'ZZ'",
            "SELECT * FROM uaps UNPIVOT (v FOR n IN (a, zz))");
    }

    @Test
    public void aMaterializedViewOverAnUnpivotCompilesBeforeItsHiddenColumnRefusesIt() {
        engine.execute("CREATE OR REPLACE TABLE uapt (a INT, b INT, c VARCHAR, f FLOAT)");
        engine.execute("CREATE OR REPLACE TABLE uapu (a INT, b VARCHAR)");
        final String star = "SELECT * FROM uapt UNPIVOT (v FOR n IN (a, b))";
        assertAnswer("REFUSED SQL compilation error: | The type of column 'B' conflicts with the type of other "
                + "columns in the UNPIVOT list.",
            "CREATE MATERIALIZED VIEW uapm AS SELECT * FROM uapu UNPIVOT (v FOR n IN (a, b))");
        assertAnswer("REFUSED SQL compilation error: | Invalid column definition list",
            "CREATE MATERIALIZED VIEW uapm (p, q, r, s) AS " + star);
        assertEngineAnswer("REFUSED SQL compilation error: | 'SYS_MV_SOURCE_PARTITION' cannot be used as a column "
            + "name for materialized views.", "CREATE MATERIALIZED VIEW uapm (p, q, r, s, u) AS " + star);
        assertAnswer("REFUSED SQL compilation error: | invalid number of result columns for set operator input "
                + "branches, expected 5, got 4 in branch 2",
            "CREATE MATERIALIZED VIEW uapm AS " + star + " UNION ALL SELECT a, b, c, f FROM uapt");
    }

    @Test
    public void theMaterializedViewsRefusalHasItsOwnCode() {
        setUpTables();
        assertAnswer("2254 XX000", """
            BEGIN
              CREATE MATERIALIZED VIEW uapm AS SELECT * FROM uaps PIVOT (SUM(b) FOR a IN (1, 2))
                UNPIVOT (v FOR n IN ("1", "2"));
              RETURN 'none';
            EXCEPTION
              WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE;
            END""");
    }
}
