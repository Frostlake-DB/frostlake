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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a plan asks of a table's rows is kept with the rows in memory and never written down: an engine that
 * starts again over its write-ahead log replays each statement over the rows as they stood when it first ran, so
 * a statement that wrote what the rows said for a plan writes the same again, reading the rows as it did then, and
 * a query after the start finds what the last of them read.
 */
public class PlanColumnFactsRestartTest {

    private static final String TYPES = "SYSTEM$TYPEOF(DAYOFYEAR(day)) || ' ' || SYSTEM$TYPEOF(LENGTH(note))";

    private static final String NOTED = "SELECT step, said FROM d.PUBLIC.steps ORDER BY step";

    @TempDir
    private Path dir;

    private EngineConfig walConfig() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        return config;
    }

    private static void run(final DatabaseEngine engine, final String sql) {
        final ExecutionResult result = engine.execute(sql);
        assertTrue(result.isSuccess(), sql + ": " + result.getErrorMessage());
    }

    /** A query's rows, cells joined by a comma and rows by a bar. */
    private static String answer(final DatabaseEngine engine, final String sql) {
        final StringBuilder rows = new StringBuilder();
        for (final Row row : engine.executeQuery(sql).getRows()) {
            final StringBuilder cells = new StringBuilder();
            for (final Object value : row.getValues()) {
                cells.append(cells.length() > 0 ? ", " : "").append(value);
            }
            rows.append(rows.length() > 0 ? " | " : "").append(cells);
        }
        return rows.toString();
    }

    private static void note(final DatabaseEngine engine, final int step) {
        run(engine, "INSERT INTO steps SELECT DISTINCT " + step + ", " + TYPES + " FROM seen");
    }

    @Test
    public void aReplayedStatementIsPlannedOverTheRowsOfItsMoment() {
        final String noted = "1, NUMBER(4,0)[SB1] NUMBER(18,0)[SB1] | 2, NUMBER(4,0)[SB1] NUMBER(18,0)[SB1]"
            + " | 3, NUMBER(4,0)[SB2] NUMBER(18,0)[SB8] | 4, NUMBER(4,0)[SB1] NUMBER(18,0)[SB1]"
            + " | 5, NUMBER(4,0)[SB1] NUMBER(18,0)[SB8] | 6, NUMBER(4,0)[SB1] NUMBER(18,0)[SB8]";
        final DatabaseEngine engine = new DatabaseEngine(walConfig());
        try {
            run(engine, "CREATE DATABASE d");
            run(engine, "USE SCHEMA d.PUBLIC");
            run(engine, "CREATE TABLE seen (id INT, day DATE, note VARCHAR)");
            run(engine, "CREATE TABLE steps (step INT, said VARCHAR)");
            run(engine, "INSERT INTO seen VALUES (1, '2026-01-01', NULL), (2, '2026-01-02', NULL)");
            note(engine, 1);
            note(engine, 2);
            run(engine, "INSERT INTO seen VALUES (100, '1990-06-15', 'said')");
            note(engine, 3);
            engine.checkpoint();
            run(engine, "DELETE FROM seen WHERE id = 100");
            note(engine, 4);
            run(engine, "BEGIN");
            run(engine, "UPDATE seen SET note = 'mine' WHERE id = 2");
            note(engine, 5);
            run(engine, "COMMIT");
            note(engine, 6);
            assertEquals(noted, answer(engine, NOTED));
        } finally {
            engine.shutdown();
        }
        final long beforeTheStart = TableStorage.factsDrawn();
        final DatabaseEngine recovered = new DatabaseEngine(walConfig());
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            assertTrue(TableStorage.factsDrawn() > beforeTheStart, "the replay read the rows for its statements");
            assertEquals(noted, answer(recovered, NOTED));
            run(recovered, "USE SCHEMA d.PUBLIC");
            final String types = "SELECT DISTINCT " + TYPES + " FROM seen";
            // What the last replayed statement read of the rows is kept, as it was when the statement first ran.
            final long before = TableStorage.factsDrawn();
            assertEquals("NUMBER(4,0)[SB1] NUMBER(18,0)[SB8]", answer(recovered, types));
            assertEquals("NUMBER(4,0)[SB1] NUMBER(18,0)[SB8]", answer(recovered, types));
            assertEquals(before, TableStorage.factsDrawn(), "the replayed rows are not read again");
            run(recovered, "INSERT INTO seen VALUES (100, '1990-06-15', 'said')");
            assertEquals("NUMBER(4,0)[SB2] NUMBER(18,0)[SB8]", answer(recovered, types));
            assertTrue(TableStorage.factsDrawn() > before, "the written rows are");
        } finally {
            recovered.shutdown();
        }
    }
}
