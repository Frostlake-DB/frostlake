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
 * PIVOTs and UNPIVOTs written one after another over a FROM item: each reads what the one before it made. What
 * {@code assertAnswer} holds is live-verified.
 */
public class PivotChainTest extends MeasuredCellsTestSupport {

    private static final String UNPIVOTED = "FROM pch UNPIVOT (v FOR n IN (a, b)) ";
    private static final String PIVOTED = "FROM pch PIVOT (SUM(b) FOR a IN (1, 2)) ";

    @BeforeEach
    public void setUpTable() {
        engine.execute("CREATE OR REPLACE TABLE pch (c VARCHAR, a INT, b INT)");
        engine.execute("INSERT INTO pch VALUES ('x', 1, 2), ('x', 2, 5), ('y', 1, 7)");
    }

    @Test
    public void twoStepsFollowEachOtherInAnyOrder() {
        assertAnswer("x|3|7 ;; y|1|7",
            "SELECT * " + UNPIVOTED + "PIVOT (SUM(v) FOR n IN ('A', 'B')) ORDER BY 1");
        assertAnswer("x|2 ;; y|null",
            "SELECT * " + PIVOTED + "PIVOT (MAX(\"1\") FOR \"2\" IN (5)) ORDER BY 1");
        assertAnswer("x|A|V|1 ;; x|A|V|2 ;; x|B|V|2 ;; x|B|V|5 ;; y|A|V|1 ;; y|B|V|7",
            "SELECT * " + UNPIVOTED + "UNPIVOT (w FOR m IN (v)) ORDER BY 1, 2, 4");
        assertAnswer("x|1|2 ;; x|2|5 ;; y|1|7",
            "SELECT * " + PIVOTED + "UNPIVOT (v FOR n IN (\"1\", \"2\")) ORDER BY 1, 2");
    }

    @Test
    public void aStepsColumnListNamesNothingForTheNext() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 86 | invalid identifier 'ONE'",
            "SELECT * " + PIVOTED + "q (c, one, two) UNPIVOT (v FOR n IN (one, two)) AS p (k, l, m) ORDER BY 1, 2");
        assertEngineAnswer("x|1|2 ;; x|2|5 ;; y|1|7", "SELECT * " + PIVOTED
            + "q (c, one, two) UNPIVOT (v FOR n IN (\"1\", \"2\")) AS p (k, l, m) ORDER BY k, l");
    }

    @Test
    public void theRelationGoesByTheLastAlias() {
        assertAnswer("x ;; x ;; y", "SELECT q.c " + PIVOTED + "q UNPIVOT (v FOR n IN (\"1\", \"2\")) ORDER BY 1");
        assertAnswer("x|2 ;; x|5 ;; y|7",
            "SELECT p.c, p.v " + PIVOTED + "UNPIVOT (v FOR n IN (\"1\", \"2\")) p ORDER BY 1, 2");
        // A PIVOT with no alias of its own goes by the table's name.
        assertAnswer("x ;; y", "SELECT pch.c FROM pch PIVOT (MAX(b) FOR a IN (1)) ORDER BY 1");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 7 | invalid identifier 'X.C'",
            "SELECT x.c FROM pch x UNPIVOT (v FOR n IN (a, b)) PIVOT (SUM(v) FOR n IN ('A'))");
        // Alone after a PIVOT, UNPIVOT is the name of the pivoted relation, as PIVOT is after an UNPIVOT.
        assertAnswer("x|2|5 ;; y|7|null", "SELECT unpivot.* " + PIVOTED + "unpivot (k, l, m) ORDER BY 1");
        assertEngineAnswer("x|A|1", "SELECT pivot.* " + UNPIVOTED + "pivot (k, l, m) ORDER BY 1, 2, 3 LIMIT 1");
    }

    @Test
    public void aChainMayBeLonger() {
        assertEngineAnswer("x|'A'|3 ;; x|'B'|7 ;; y|'A'|1 ;; y|'B'|7", "SELECT * " + UNPIVOTED
            + "PIVOT (SUM(v) FOR n IN ('A', 'B')) UNPIVOT (w FOR m IN (\"'A'\", \"'B'\")) z ORDER BY 1, 2");
        assertEngineAnswer("x|2|5 ;; y|7|null", "SELECT z.* " + PIVOTED
            + "UNPIVOT (v FOR n IN (\"1\", \"2\")) PIVOT (MAX(v) FOR n IN (ANY)) z (k, p, q) ORDER BY k");
    }

    @Test
    public void aSampleAJoinAndAFilterFollowTheChain() {
        final String chain = UNPIVOTED + "PIVOT (SUM(v) FOR n IN ('A', 'B')) ";
        assertEngineAnswer("x|3|7 ;; y|1|7", "SELECT * " + chain + "SAMPLE (100) ORDER BY 1");
        assertEngineAnswer("y|7", "SELECT c, \"'B'\" " + chain + "WHERE \"'A'\" = 1");
        assertEngineAnswer("x|7|x", "SELECT z.c, z.\"'B'\", j.k " + chain
            + "z JOIN (SELECT 'x' k) j ON j.k = z.c");
        assertEngineAnswer("x|x", "SELECT z.c, k FROM (SELECT 'x' k) j JOIN pch UNPIVOT (v FOR n IN (a, b)) "
            + "PIVOT (SUM(v) FOR n IN (ANY)) z ON z.c = j.k");
    }

    @Test
    public void aMissingColumnIsRefusedWhereItIsNamed() {
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 42 | invalid identifier 'ZZ'",
            "SELECT * FROM pch UNPIVOT (v FOR n IN (a, zz))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 29 | invalid identifier 'ZZ'",
            "SELECT * FROM pch PIVOT (SUM(zz) FOR a IN (1, 2))");
        assertAnswer("REFUSED SQL compilation error: error line 1 at position 36 | invalid identifier 'ZZ'",
            "SELECT * FROM pch PIVOT (SUM(b) FOR zz IN (1, 2))");
        assertEngineAnswer("REFUSED SQL compilation error: error line 1 at position 64 | invalid identifier 'ZZ'",
            "SELECT * " + UNPIVOTED + "PIVOT (SUM(v) FOR zz IN ('A'))");
    }
}
