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
 * In a scalar subquery of a select list or a HAVING, MIN or MAX of one bare column of a table the outer
 * query reads is that table's own least or greatest value — whatever the outer WHERE keeps and whichever group
 * the row is in — and COUNT of such a column counts the subquery's rows. The subquery reads one stored table
 * with no filter, join or grouping and writes an aggregate of its own first. SUM, AVG, DISTINCT, LISTAGG, an
 * expression argument, a view or a derived table as the outer relation, an outer aggregate standing alone and
 * a subquery in a WHERE are refused. Every cell is live-verified.
 */
public class OuterAggregateStatisticsRestrictedTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void seed() {
        engine.execute("CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE fz2 (id INT, b BOOLEAN)");
        engine.execute("INSERT INTO fz2 VALUES (5, TRUE), (7, FALSE)");
        engine.execute("CREATE OR REPLACE TABLE g (id INT, v INT)");
        engine.execute("INSERT INTO g VALUES (5, 50), (6, 60)");
        engine.execute("CREATE OR REPLACE TABLE h (id INT, v INT)");
        engine.execute("INSERT INTO h VALUES (1, 10), (2, 20), (3, 30)");
        engine.execute("CREATE OR REPLACE VIEW fzv AS SELECT * FROM fz");
    }

    @Test
    public void everyOtherOuterAggregateIsRefused() {
        assertCells(new String[][] {
            {"SELECT id, (SELECT COUNT(*) + SUM(fz.id) FROM h) FROM fz ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(h.v) + AVG(fz.id) FROM h) FROM fz ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MIN(fz.id) FROM fz f2) FROM fz GROUP BY id ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(f2.id) + SUM(fz.id) FROM fz f2) FROM fz ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(f2.id) + MIN(fz.id + 1) FROM fz f2) FROM fz ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(f2.id) + MIN(fzv.id) FROM fz f2) FROM fzv ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(f2.id) + MIN(d.id) FROM fz f2) FROM (SELECT * FROM fz) d ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id FROM fz WHERE id = (SELECT MAX(f2.id) + MIN(fz.id) - 7 FROM fz f2) ORDER BY id",
                "REFUSED SQL compilation error: | Subquery containing correlated aggregate function "
                    + "[MIN(FZ.ID)] can only appear in having or select clause"},
            {"SELECT id, (SELECT MAX(f2.id) + MIN(fz.id) FROM fz f2, g) FROM fz ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v) + SUM(h.v) FROM g) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v) + SUM(h.v) FROM g) FROM h GROUP BY id ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MIN(h.id) FROM g) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MIN(h.id) + 1 FROM g) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v) + MIN(h.id) FROM g WHERE g.id > 5) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v) + MIN(h.id) FROM g WHERE FALSE) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v) + COUNT(DISTINCT h.id) FROM g) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v + h.id) FROM g) FROM h ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(g.v) || '-' || LISTAGG(h.id, ',') FROM g) FROM h ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT MIN(fz.id) + MAX(fz.id) + COUNT(f2.id) FROM fz f2) FROM fz GROUP BY id ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT MIN(fz.id) FROM g) FROM fz GROUP BY id ORDER BY id", unsupportedAt(12)},
            {"SELECT b, (SELECT MIN(fz.id) FROM g) FROM fz GROUP BY b ORDER BY b", unsupportedAt(11)},
            {"SELECT b, (SELECT COUNT(*) + SUM(fz.id) FROM g) FROM fz GROUP BY b ORDER BY b", unsupportedAt(11)},
            {"SELECT id, (SELECT MAX(f2.id) + MIN(fz.id) FROM fz f2 WHERE f2.id > 5) FROM fz GROUP BY id ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(f2.id) + MIN(fz.id) FROM fz f2 GROUP BY f2.b ORDER BY 1 LIMIT 1) FROM fz "
                + "GROUP BY id ORDER BY id",
                unsupportedAt(12)},
            {"SELECT id, (SELECT MAX(f2.id + fz.id) FROM fz f2) FROM fz GROUP BY id ORDER BY id", unsupportedAt(12)},
            {"SELECT id, (SELECT COUNT(DISTINCT fz.id) + MAX(f2.id) FROM fz f2) FROM fz GROUP BY id ORDER BY id",
                unsupportedAt(12)},
        });
    }
}
