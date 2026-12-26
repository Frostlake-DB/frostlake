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
 * Where a membership over a query may stand, and what it answers (live-verified): a NOT IN over a query that reads
 * nothing of the outer row is refused outside the WHERE — in the select list, a CASE there, the HAVING and the
 * ORDER BY — where the query's one column may hold NULL; a correlated IN over an aggregate is refused in a select
 * list for a filter only a WHERE's semi-join takes — an OR, an inequality, an outer name alone — and for an item
 * turning the aggregate's NULL into a value; a probe that is NULL whatever row is read, a derived relation's NULL
 * constant among them, makes a membership UNKNOWN whatever the query answers.
 */
public class MembershipPlacementRestrictedTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void createTheTables() {
        assertCells(new String[][] {
            {"CREATE OR REPLACE TABLE fz (id INT, b BOOLEAN, s VARCHAR)", "Table FZ successfully created."},
            {"INSERT INTO fz VALUES (5, TRUE, 'a'), (7, FALSE, 'b')", "2"},
            {"CREATE OR REPLACE TABLE g (id INT, v INT, s VARCHAR)", "Table G successfully created."},
            {"INSERT INTO g VALUES (5, 50, 'a'), (6, 60, 'c')", "2"},
            {"CREATE OR REPLACE TABLE fo (id INT, k VARCHAR)", "Table FO successfully created."},
            {"INSERT INTO fo VALUES (5, 'a'), (7, 'b'), (9, 'd'), (NULL, 'a'), (NULL, 'b')", "5"},
            {"CREATE OR REPLACE TABLE gn (id INT, k VARCHAR)", "Table GN successfully created."},
            {"INSERT INTO gn VALUES (NULL, 'a'), (5, 'a'), (6, 'c'), (NULL, 'd')", "4"},
            {"CREATE OR REPLACE TABLE fn (id INT, n INT)", "Table FN successfully created."},
            {"INSERT INTO fn VALUES (0, NULL), (2, 1), (5, NULL)", "3"},
            {"CREATE OR REPLACE TABLE n (k INT)", "Table N successfully created."},
            {"INSERT INTO n VALUES (2), (10)", "2"},
            {"CREATE OR REPLACE TABLE s (t VARCHAR)", "Table S successfully created."},
            {"INSERT INTO s VALUES ('02'), ('10.0'), ('x')", "3"},
            {"CREATE OR REPLACE TABLE gnn (id INT NOT NULL)", "Table GNN successfully created."},
            {"INSERT INTO gnn VALUES (5), (6)", "2"},
        });
    }

    @Test
    public void aCorrelatedInOverAnAggregateIsRefusedForAFilterOnlyAWhereTakes() {
        assertCells(new String[][] {
            {"SELECT id, id IN (SELECT MAX(g.id) FROM g WHERE g.id = fz.id OR g.s = fz.s) FROM fz ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 18"},
            {"SELECT id, id IN (SELECT MAX(g.id) FROM g WHERE g.id > fn.id) FROM fn ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 18"},
            {"SELECT id, id IN (SELECT MAX(g.id) FROM g WHERE fn.id = 5) FROM fn ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 18"},
            {"SELECT id, 0 IN (SELECT COALESCE(SUM(g.v), 0) FROM g WHERE g.id = fn.id) FROM fn ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 17"},
            {"SELECT id, 0 IN (SELECT ZEROIFNULL(MAX(g.v)) FROM g WHERE g.id = fn.id) FROM fn ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 17"},
            {"SELECT id FROM fz WHERE id IN (SELECT MAX(g.id) FROM g WHERE g.id = fz.id OR g.s = fz.s) ORDER BY id",
                "5"},
            {"SELECT id FROM fn WHERE id IN (SELECT MAX(g.id) FROM g WHERE g.id > fn.id) ORDER BY id",
                "REFUSED SQL compilation error: | Unsupported subquery type cannot be evaluated at line 1, "
                + "position 31"},
            {"SELECT id, id IN (SELECT MAX(g.id) FROM g WHERE g.id = fz.id) FROM fz ORDER BY id", "5|true ;; 7|false"},
            {"SELECT id, id IN (SELECT MAX(g.id) FROM g WHERE g.s = fz.s AND g.v > 1) FROM fz ORDER BY id",
                "5|true ;; 7|false"},
            {"SELECT id, id NOT IN (SELECT MAX(g.id) FROM g WHERE g.id > fz.id) FROM fz ORDER BY id",
                "5|true ;; 7|null"},
            {"SELECT id, 1 IN (SELECT SUM(g.v) / 50 FROM g WHERE g.id = fn.id) FROM fn ORDER BY id",
                "0|false ;; 2|false ;; 5|true"},
        });
    }
}
