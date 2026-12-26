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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.operators.ChunkSkipping;
import dev.frostlake.executor.operators.WhereOperator;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A chunk's statistics are drawn from the rows an engine holds, never saved: an engine restored from a saved state
 * and one recovered from its write-ahead log answer a filter on a clustering key as the engine before them did, and
 * skip the same chunks, from their first query on - for a table and for a dynamic table. The tables hold 5,000
 * rows in the order of their key {@code k}, 1,000 rows a value, so the last of their five chunks holds one value
 * of it and the others two.
 */
public class ChunkSkippingAfterRestartTest {

    private static final String[] QUERIES = {
        "SELECT id, k, v FROM d.PUBLIC.t WHERE k = 3 AND v = 2 ORDER BY id LIMIT 3",
        "SELECT COUNT(*), MIN(id), MAX(id) FROM d.PUBLIC.t WHERE k >= 4",
        "SELECT COUNT(*), MIN(id), MAX(id) FROM d.PUBLIC.dt WHERE k = 1",
        "SELECT COUNT(*) FROM d.PUBLIC.dt WHERE k IN (0, 4) AND v = 6"};

    @TempDir
    Path dir;

    private static void build(final DatabaseEngine engine) {
        engine.executeQuery("CREATE DATABASE d");
        engine.executeQuery("CREATE TABLE d.PUBLIC.t (id INT, k INT, v INT) CLUSTER BY (k)");
        engine.executeQuery("INSERT INTO d.PUBLIC.t SELECT SEQ4(), FLOOR(SEQ4() / 1000), SEQ4() % 7"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 5000))");
        engine.executeQuery("CREATE DYNAMIC TABLE d.PUBLIC.dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH"
            + " CLUSTER BY (k) AS SELECT id, k, v FROM d.PUBLIC.t");
        engine.executeQuery("UPDATE d.PUBLIC.t SET v = 9 WHERE id = 4999");
    }

    /** Every query's answer with the chunks its filter read and skipped and the rows it evaluated. */
    private static String answers(final DatabaseEngine engine) {
        final StringBuilder out = new StringBuilder();
        for (final String sql : QUERIES) {
            final long read = ChunkSkipping.chunksRead();
            final long skipped = ChunkSkipping.chunksSkipped();
            final long evaluated = WhereOperator.rowsEvaluated();
            final ResultSet rows = engine.executeQuery(sql);
            for (final Row row : rows.getRows()) {
                out.append(row.getValues()).append(' ');
            }
            out.append("read=").append(ChunkSkipping.chunksRead() - read).append(" skipped=")
                .append(ChunkSkipping.chunksSkipped() - skipped).append(" rows=")
                .append(WhereOperator.rowsEvaluated() - evaluated).append('\n');
        }
        return out.toString();
    }

    private static final String EXPECTED = """
        [3005, 3, 2] [3012, 3, 2] [3019, 3, 2] read=2 skipped=3 rows=2048
        [1000, 4000, 4999] read=2 skipped=3 rows=1928
        [1000, 1000, 1999] read=2 skipped=3 rows=2048
        [285] read=5 skipped=0 rows=5000
        """;

    @Test
    public void anEngineRestoredFromASavedStateSkipsTheSameChunks() throws Exception {
        final DatabaseEngine source = new DatabaseEngine();
        final DatabaseEngine restored = new DatabaseEngine();
        try {
            build(source);
            assertEquals(EXPECTED, answers(source));
            source.checkpointStateTo(dir.resolve("state"));
            restored.restoreStateFrom(dir.resolve("state"));
            assertEquals(EXPECTED, answers(restored));
            restored.executeQuery("DELETE FROM d.PUBLIC.t WHERE k = 4");
            restored.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.dt REFRESH");
            assertEquals("""
                [3005, 3, 2] [3012, 3, 2] [3019, 3, 2] read=2 skipped=2 rows=1952
                [0, null, null] read=0 skipped=4 rows=0
                [1000, 1000, 1999] read=2 skipped=2 rows=2048
                [142] read=3 skipped=1 rows=3072
                """, answers(restored));
        } finally {
            restored.shutdown();
            source.shutdown();
        }
    }

    @Test
    public void anEngineRecoveredFromItsWriteAheadLogSkipsTheSameChunks() throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine first = new DatabaseEngine(config);
        try {
            build(first);
            assertEquals(EXPECTED, answers(first));
        } finally {
            first.shutdown();
        }
        final EngineConfig again = new EngineConfig();
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine recovered = new DatabaseEngine(again);
        try {
            assertEquals(EXPECTED, answers(recovered));
        } finally {
            recovered.shutdown();
        }
    }

    @Test
    public void anEngineThatKeepsNoSnapshotsSkipsTheSameChunks() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_TIME_TRAVEL_ENABLED, "false");
        final DatabaseEngine engine = new DatabaseEngine(config);
        try {
            build(engine);
            assertEquals(EXPECTED, answers(engine));
            // Rows rewritten where they stand, with no snapshot taken after: the next scan takes the chunks anew.
            engine.executeQuery("UPDATE d.PUBLIC.t SET k = 9 WHERE id IN (10, 3000)");
            final long read = ChunkSkipping.chunksRead();
            final long skipped = ChunkSkipping.chunksSkipped();
            assertEquals("[2, 10, 3000]", String.valueOf(engine.executeQuery(
                "SELECT COUNT(*), MIN(id), MAX(id) FROM d.PUBLIC.t WHERE k = 9").getRows().get(0).getValues()));
            assertEquals("2 read, 3 skipped", (ChunkSkipping.chunksRead() - read) + " read, "
                + (ChunkSkipping.chunksSkipped() - skipped) + " skipped");
            engine.executeQuery("DELETE FROM d.PUBLIC.t WHERE id < 1024");
            assertEquals("[1, 3000, 3000]", String.valueOf(engine.executeQuery(
                "SELECT COUNT(*), MIN(id), MAX(id) FROM d.PUBLIC.t WHERE k = 9").getRows().get(0).getValues()));
            assertEquals("[999, 3001, 3999]", String.valueOf(engine.executeQuery(
                "SELECT COUNT(*), MIN(id), MAX(id) FROM d.PUBLIC.t WHERE k = 3").getRows().get(0).getValues()));
        } finally {
            engine.shutdown();
        }
    }

    /** A dynamic table over rows whose key takes five values in turn: every chunk of its refresh holds all five. */
    private static void buildMixed(final DatabaseEngine engine) {
        engine.executeQuery("CREATE DATABASE m");
        engine.executeQuery("CREATE TABLE m.PUBLIC.t (id INT, k INT)");
        engine.executeQuery("INSERT INTO m.PUBLIC.t SELECT SEQ4(), SEQ4() % 5 FROM TABLE(GENERATOR(ROWCOUNT => 5120))");
        engine.executeQuery("CREATE DYNAMIC TABLE m.PUBLIC.dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH"
            + " CLUSTER BY (k) AS SELECT id, k FROM m.PUBLIC.t");
    }

    /** A read of one key value: its answer, what its filter read, and whether the rows were laid out for it. */
    private static String keyRead(final DatabaseEngine engine) {
        final long read = ChunkSkipping.chunksRead();
        final long skipped = ChunkSkipping.chunksSkipped();
        final long laidOut = DynamicTable.rowsGrouped();
        final StringBuilder out = new StringBuilder();
        for (final Row row : engine.executeQuery(
                "SELECT MIN(id), MAX(id), COUNT(*) FROM m.PUBLIC.dt WHERE k = 2").getRows()) {
            out.append(row.getValues());
        }
        return out + " read=" + (ChunkSkipping.chunksRead() - read) + " skipped="
            + (ChunkSkipping.chunksSkipped() - skipped) + " laidOut=" + (DynamicTable.rowsGrouped() - laidOut);
    }

    @Test
    public void theRowsADynamicTableLaidOutGroupedAreLaidOutAgainAfterARestart() throws Exception {
        final DatabaseEngine source = new DatabaseEngine();
        final DatabaseEngine restored = new DatabaseEngine();
        try {
            buildMixed(source);
            assertEquals("[2, 5117, 1024] read=1 skipped=4 laidOut=1", keyRead(source));
            assertEquals("[2, 5117, 1024] read=1 skipped=4 laidOut=0", keyRead(source));
            source.checkpointStateTo(dir.resolve("mixed"));
            restored.restoreStateFrom(dir.resolve("mixed"));
            // Nothing of the grouping was saved: the first read on the key lays the restored rows out.
            assertEquals("[2, 5117, 1024] read=1 skipped=4 laidOut=1", keyRead(restored));
            assertEquals("[2, 5117, 1024] read=1 skipped=4 laidOut=0", keyRead(restored));
        } finally {
            restored.shutdown();
            source.shutdown();
        }
        Files.createDirectories(dir.resolve("logged").resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("logged").resolve("wal.log").toString());
        final DatabaseEngine first = new DatabaseEngine(config);
        try {
            buildMixed(first);
            assertEquals("[2, 5117, 1024] read=1 skipped=4 laidOut=1", keyRead(first));
        } finally {
            first.shutdown();
        }
        final EngineConfig again = new EngineConfig();
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("logged").resolve("wal.log").toString());
        final DatabaseEngine recovered = new DatabaseEngine(again);
        try {
            assertEquals("[2, 5117, 1024] read=1 skipped=4 laidOut=1", keyRead(recovered));
        } finally {
            recovered.shutdown();
        }
    }
}
