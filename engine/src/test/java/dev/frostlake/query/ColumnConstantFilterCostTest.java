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
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;

import org.junit.jupiter.api.Test;

/**
 * A filter comparing a column with a constant is judged for folding once for the query, not once for each row:
 * the judgement reads the column's whole range, so judging it per row walked the table once for every row of it,
 * and a filter over sixty thousand rows took half a minute. The bound here is a hundred times what it takes now.
 */
public class ColumnConstantFilterCostTest {

    @Test
    public void aFilterOverManyRowsReadsTheColumnsRangeOnce() {
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig());
        try {
            engine.execute("CREATE DATABASE COST_DB");
            engine.execute("USE SCHEMA COST_DB.PUBLIC");
            engine.execute("CREATE TABLE WIDE (ID INT, PAYLOAD VARCHAR)");
            engine.execute("INSERT INTO WIDE SELECT SEQ8(), 'p' FROM TABLE(GENERATOR(ROWCOUNT => 60000))");
            // The fastest of three runs of the queries is timed, so that a pause of the machine in one run is not
            // counted; the DELETE, which changes the table, runs once.
            long queries = Long.MAX_VALUE;
            for (int run = 0; run < 3; run++) {
                final long started = System.nanoTime();
                assertEquals(59999L, number(engine, "SELECT MAX(ID) FROM WIDE WHERE ID > 10"));
                assertEquals(59989L, number(engine, "SELECT COUNT(*) FROM WIDE WHERE ID > 10"));
                queries = Math.min(queries, (System.nanoTime() - started) / 1_000_000L);
            }
            final long started = System.nanoTime();
            assertEquals(10L, engine.execute("DELETE FROM WIDE WHERE ID >= 59990").getRowsAffected());
            final long millis = queries + (System.nanoTime() - started) / 1_000_000L;
            assertEquals(59990L, number(engine, "SELECT COUNT(*) FROM WIDE"));
            assertTrue(millis < 10_000L, "three filters over 60,000 rows took " + millis + " ms");
        } finally {
            engine.shutdown();
        }
    }

    private static long number(final DatabaseEngine engine, final String sql) {
        return ((Number) engine.execute(sql).getResultSets().get(0).getRows().get(0).getValue(0)).longValue();
    }
}
