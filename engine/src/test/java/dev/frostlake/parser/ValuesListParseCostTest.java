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
package dev.frostlake.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.Test;

/**
 * A multi-row {@code INSERT ... VALUES} is parsed in time that grows with its rows, not with their square: each
 * tuple's "is there another?" is decided at the next token. While the bare {@code FROM VALUES} list, which a
 * comma and the next FROM item may follow, shared its rule with every other tuple list, each tuple read ahead to
 * the end of the list, and sixteen thousand rows took seconds to parse. The bare form, a parenthesized one and a
 * MERGE's source read as before.
 */
public class ValuesListParseCostTest {

    private static final int ROWS = 40000;

    @Test
    public void aLongInsertIsParsedInLinearTime() {
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig());
        try {
            engine.execute("CREATE DATABASE V_DB");
            engine.execute("USE SCHEMA V_DB.PUBLIC");
            engine.execute("CREATE TABLE V (N INT, S VARCHAR)");
            final StringBuilder sql = new StringBuilder("INSERT INTO V VALUES ");
            for (int i = 0; i < ROWS; i++) {
                sql.append(i == 0 ? "" : ",").append('(').append(i).append(",'v").append(i).append("')");
            }
            // The fastest of three inserts is timed, so that a pause of the machine in one run is not counted.
            long best = Long.MAX_VALUE;
            for (int run = 1; run <= 3; run++) {
                final long started = System.nanoTime();
                assertEquals(ROWS, engine.execute(sql.toString()).getRowsAffected());
                best = Math.min(best, (System.nanoTime() - started) / 1_000_000L);
                assertEquals((long) ROWS * run, number(engine, "SELECT COUNT(*) FROM V"));
            }
            assertTrue(best < 8000L, ROWS + " rows took " + best + " ms to insert at the fastest");
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void everyWayOfWritingAValuesListStillReads() {
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig());
        try {
            engine.execute("CREATE DATABASE V_DB");
            engine.execute("USE SCHEMA V_DB.PUBLIC");
            engine.execute("CREATE TABLE V (N INT, S VARCHAR)");
            engine.execute("INSERT INTO V VALUES (1, 'a'), (2, 'b')");
            assertEquals(3L, number(engine, "SELECT SUM(COLUMN1) FROM VALUES (1), (2)"));
            assertEquals(4L, number(engine, "SELECT COUNT(*) FROM VALUES (1), (2) X, V"));
            assertEquals(4L, number(engine, "SELECT COUNT(*) FROM VALUES (1), (2) AS X, (SELECT 1 A UNION ALL SELECT 2) Y"));
            assertEquals(3L, number(engine, "SELECT SUM(A) FROM (VALUES (1), (2)) AS X (A)"));
            assertEquals(30L, number(engine, "SELECT SUM(A.COLUMN1 * B.N) FROM VALUES (10) A JOIN V B ON B.N < 3"));
            engine.execute("MERGE INTO V USING (VALUES (2, 'z'), (3, 'c')) S (N, S) ON V.N = S.N"
                + " WHEN MATCHED THEN UPDATE SET S = S.S WHEN NOT MATCHED THEN INSERT VALUES (S.N, S.S)");
            assertEquals(3L, number(engine, "SELECT COUNT(*) FROM V"));
            assertEquals(1L, number(engine, "SELECT COUNT(*) FROM V WHERE S = 'z'"));
        } finally {
            engine.shutdown();
        }
    }

    private static long number(final DatabaseEngine engine, final String sql) {
        return ((Number) engine.execute(sql).getResultSets().get(0).getRows().get(0).getValue(0)).longValue();
    }
}
