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

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.AnyCorrelatedSubqueries;
import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.EngineOnlyAnswers;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;

/**
 * A correlated filter whose operand mixes the inner and the outer row, {@code g.id + fz.id > 10}, is computed for each
 * outer row, whether the relations' statistics settle it - true on every row, or false on every row - or leave it open:
 * under a comparison, an IN list, a function, a negation, a join's ON, a HAVING and an EXISTS. The answers of the
 * filters the statistics leave open are the engine's own; every other cell is live-verified.
 */
@AnyCorrelatedSubqueries
public class CorrelatedFilterFoldTest extends BaseDatabaseTest {

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE TABLE h (k INT, w INT)");
        engine.execute("INSERT INTO h VALUES (5, 500), (7, 700)");
    }

    /** The subquery's value for each row of FZ, as {@code SELECT id, <subquery> FROM fz ORDER BY id} reads it. */
    private String perRow(final String subquery) {
        final ResultSet result = engine.executeQuery("SELECT id, " + subquery + " FROM fz ORDER BY id");
        final StringBuilder text = new StringBuilder();
        for (int r = 0; r < result.getRowCount(); r++) {
            text.append(r > 0 ? " | " : "").append(result.getRows().get(r).getValue(0))
                .append(", ").append(result.getRows().get(r).getValue(1));
        }
        return text.toString();
    }

    @Test
    public void aSettledFilterIsAnswered() {
        // The sum lies in [10, 13], which no value of h.k, g.v or the bounds below can meet.
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g JOIN h ON h.k = g.id + fz.id)"));
        assertEquals("5, null | 7, null",
            perRow("(SELECT SUM(v) FROM g JOIN h ON h.k = g.id WHERE h.k = g.id + fz.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g JOIN h ON h.k + fz.id = g.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g, h WHERE h.k = g.id + fz.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.v = g.id + fz.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g JOIN h ON NOT (h.w > fz.id))"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g JOIN h ON h.k * 1 = g.id + fz.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id >= g.v)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id = g.v + fz.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id IN (g.v))"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id IS NULL)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id = 10 + fz.id)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id * fz.id = g.v)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE ABS(g.id - fz.id) = g.v)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id IN (g.v, 5))"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id BETWEEN g.v AND 20)"));
        // Settled the other way, so every row of the inner relation survives.
        assertEquals("5, 220 | 7, 220", perRow("(SELECT SUM(v) FROM g JOIN h ON g.id + fz.id > 0)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id > 0)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id BETWEEN 1 AND 20)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE NOT (g.id + fz.id IN (5)))"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id <> g.v)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id IS NOT NULL)"));
        // A settled conjunct or disjunct settles the whole filter, and an EXISTS reads the same rule.
        assertEquals("5, null | 7, null",
            perRow("(SELECT SUM(v) FROM g JOIN h ON h.k = g.id + fz.id AND h.w > 0)"));
        assertEquals("5, null | 7, null",
            perRow("(SELECT SUM(v) FROM g JOIN h ON h.k = g.id + fz.id OR h.w = 0)"));
        assertEquals("5 | 7", rowsOf("SELECT id FROM fz WHERE EXISTS (SELECT 1 FROM g WHERE g.id + fz.id > 0) ORDER BY id"));
    }

    /** Each row's first cell, rows joined by bars. */
    private String rowsOf(final String sql) {
        final ResultSet result = engine.executeQuery(sql);
        final StringBuilder text = new StringBuilder();
        for (int r = 0; r < result.getRowCount(); r++) {
            text.append(r > 0 ? " | " : "").append(result.getRows().get(r).getValue(0));
        }
        return text.toString();
    }

    @Test
    public void anOpenFilterIsAnswered() {
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id = 10) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|100 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g JOIN h ON g.id + fz.id = 10) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|60 ;; 7|110",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id <> 10) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id IN (5, 10)) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|60 ;; 7|110",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id NOT IN (5, 10)) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE ABS(g.id - fz.id) = 0) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE GREATEST(g.id, fz.id) = 5) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id - fz.id = 0) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|110 ;; 7|110",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id LIKE '1%') FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|60 ;; 7|110",
            "SELECT id, (SELECT SUM(v) FROM g WHERE NOT (g.id = fz.id)) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|60 ;; 7|110",
            "SELECT id, (SELECT SUM(v) FROM g WHERE NOT (g.id + fz.id = 10)) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id = 10 AND g.id = 5) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|50",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id = 10 OR g.id = 5) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id = fz.id AND g.v + fz.id = 55) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|null ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g HAVING SUM(g.id + fz.id) = 10) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id = 10 GROUP BY g.id) FROM fz ORDER BY id");
        // A bare outer boolean and a derived table's outer filter.
        EngineOnlyAnswers.assertAnswer(engine, "5|220 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g JOIN h ON fz.b) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g JOIN h ON h.k = g.id AND fz.b) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|110 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM (SELECT v FROM g WHERE fz.b)) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5",
            "SELECT id FROM fz WHERE EXISTS (SELECT 1 FROM g WHERE g.id + fz.id = 10) ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5 ;; 7",
            "SELECT id FROM fz WHERE EXISTS (SELECT 1 FROM g WHERE NOT (g.id = fz.id)) ORDER BY id");
    }

    @Test
    public void aBoundInsideOrOutsideTheOperandsRangeIsAnswered() {
        // g.id + fz.id lies in [10, 13]: a bound outside it keeps every row or none, one inside some.
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id > 0)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id >= 10)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id < 10)"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id = 0)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE g.id + fz.id <> 0)"));
        EngineOnlyAnswers.assertAnswer(engine, "5|60 ;; 7|110",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id > 10) FROM fz ORDER BY id");
        EngineOnlyAnswers.assertAnswer(engine, "5|50 ;; 7|null",
            "SELECT id, (SELECT SUM(v) FROM g WHERE g.id + fz.id <= 10) FROM fz ORDER BY id");
    }

    @Test
    public void aPlainCorrelationStillAnswers() {
        assertEquals("5, 50 | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id = fz.id)"));
        assertEquals("5, 50 | 7, null", perRow("(SELECT SUM(v) FROM g WHERE g.id = fz.id + 0)"));
        assertEquals("5, 110 | 7, null", perRow("(SELECT SUM(v) FROM g WHERE fz.id = 5)"));
        assertEquals("5, 110 | 7, 110", perRow("(SELECT SUM(v) FROM g WHERE fz.id IN (5, 7))"));
        assertEquals("5, null | 7, null", perRow("(SELECT SUM(v) FROM g WHERE fz.id + 1 = 10)"));
    }
}
