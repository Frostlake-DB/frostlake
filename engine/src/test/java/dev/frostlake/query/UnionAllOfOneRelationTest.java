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

import dev.frostlake.BaseDatabaseTest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A UNION ALL whose arms read one relation holds each of its rows twice, and each time it is a row of its own: a
 * window numbers both, beside a QUALIFY too, and what a select item draws is drawn for each.
 */
public class UnionAllOfOneRelationTest extends BaseDatabaseTest {

    /** A relation B that holds the rows of T twice, by every way to read one relation in two arms. */
    private static final String[] TWICE = {
        "WITH c AS (SELECT * FROM t), b AS (SELECT * FROM c UNION ALL SELECT * FROM c) ",
        "WITH b AS (SELECT * FROM t UNION ALL SELECT * FROM t) ",
        "WITH b AS (SELECT * FROM v UNION ALL SELECT * FROM v) ",
        "WITH b AS (SELECT * FROM (SELECT id, k FROM t) UNION ALL SELECT * FROM (SELECT id, k FROM t)) ",
        "WITH b AS (SELECT * FROM t UNION ALL BY NAME SELECT * FROM t) ",
        "WITH c AS (SELECT * FROM t), b AS (SELECT x.id, x.k FROM c x JOIN c y ON x.k = y.k) "};

    @Override
    protected void setupTest() {
        engine.execute("CREATE TABLE t (id INT, k INT)");
        engine.execute("INSERT INTO t VALUES (7, 1), (8, 1)");
        engine.execute("CREATE VIEW v AS SELECT * FROM t");
    }

    private void assertAnswers(final String rows, final String query) {
        for (final String twice : TWICE) {
            assertEquals(rows, engine.executeQuery(twice + query).getRows().toString(), twice + query);
        }
    }

    private void assertWindow(final String rows, final String window) {
        final String shown = "SELECT id, " + window + " AS n FROM b";
        final String order = " ORDER BY id, n NULLS FIRST";
        assertAnswers(rows, shown + order);
        assertAnswers(rows, shown + " QUALIFY n IS NOT NULL OR id > 0" + order);
        assertAnswers(rows, shown + " QUALIFY " + window + " IS NOT NULL OR id > 0" + order);
    }

    @Test
    public void aWindowReadsEachOfTheTwoRows() {
        // Keys that are columns, and keys that are expressions.
        assertWindow("[[7, 1], [7, 2], [8, 3], [8, 4]]", "ROW_NUMBER() OVER (PARTITION BY k ORDER BY id)");
        assertWindow("[[7, 1], [7, 2], [8, 3], [8, 4]]", "ROW_NUMBER() OVER (PARTITION BY k + 0 ORDER BY id + 0)");
        assertWindow("[[7, 1], [7, 1], [8, 3], [8, 3]]", "RANK() OVER (ORDER BY id)");
        assertWindow("[[7, 1], [7, 1], [8, 2], [8, 2]]", "DENSE_RANK() OVER (ORDER BY id)");
        assertWindow("[[7, 1], [7, 2], [8, 3], [8, 4]]", "NTILE(4) OVER (ORDER BY id)");
        assertWindow("[[7, 7], [7, 14], [8, 22], [8, 30]]",
            "SUM(id) OVER (ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW)");
        assertWindow("[[7, null], [7, 7], [8, 7], [8, 8]]", "LAG(id) OVER (ORDER BY id)");
        assertWindow("[[7, 7], [7, 8], [8, null], [8, 8]]", "LEAD(id) OVER (ORDER BY id)");
        assertWindow("[[7, 7], [7, 7], [8, 7], [8, 8]]",
            "FIRST_VALUE(id) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND CURRENT ROW)");
    }

    @Test
    public void aWindowInTheQualifyAloneKeepsOneOfTheTwo() {
        assertAnswers("[[7]]", "SELECT id FROM b QUALIFY ROW_NUMBER() OVER (PARTITION BY k ORDER BY id) = 2");
        assertAnswers("[[7]]", "SELECT id FROM b QUALIFY ROW_NUMBER() OVER (PARTITION BY k + 0 ORDER BY id) = 2");
        assertAnswers("[[8]]", "SELECT id FROM b QUALIFY LAG(id) OVER (ORDER BY id) = 8");
    }

    @Test
    public void whatASelectItemDrawsIsDrawnForEachOfTheTwo() {
        assertAnswers("[[0], [1], [2], [3]]", "SELECT SEQ4() AS s FROM b WHERE s >= 0 ORDER BY s");
        assertAnswers("[[4]]", "SELECT COUNT(DISTINCT s) FROM (SELECT SEQ4() AS s, ROW_NUMBER() OVER (ORDER BY s) AS n"
            + " FROM b)");
        assertAnswers("[[4]]", "SELECT COUNT(DISTINCT r) FROM (SELECT RANDOM() AS r FROM b WHERE r IS NOT NULL)");
        assertAnswers("[[4]]", "SELECT COUNT(DISTINCT r) FROM (SELECT RANDOM() AS r, ROW_NUMBER() OVER (ORDER BY r)"
            + " AS n FROM b)");
    }

    @Test
    public void aRelationReadThriceHoldsThreeRows() {
        assertEquals("[[1], [2], [3]]", engine.executeQuery("WITH c AS (SELECT 7 AS id), b AS (SELECT * FROM c UNION"
            + " ALL SELECT * FROM c UNION ALL SELECT * FROM c) SELECT ROW_NUMBER() OVER (ORDER BY id) AS n FROM b"
            + " QUALIFY n > 0 ORDER BY n").getRows().toString());
    }
}
