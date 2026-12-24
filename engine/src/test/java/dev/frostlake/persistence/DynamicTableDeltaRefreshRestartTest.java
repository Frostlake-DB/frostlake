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
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a dynamic table keeps to refresh by the change of its input is the engine's own, in memory: an engine that
 * restored from a saved state holds the rows each table held, reads each table's query whole at its first refresh,
 * and follows the change of the input again from the next; an engine recovered from its write-ahead log ran the
 * log's statements again, and follows the change at once.
 */
public class DynamicTableDeltaRefreshRestartTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH REFRESH_MODE = INCREMENTAL AS ";
    private static final String LATEST = "SELECT row_id, k, v, items FROM d.PUBLIC.raw"
        + " QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY k ORDER BY row_id DESC)";
    private static final String FLAT = "SELECT l.k, e.value::INT AS item FROM d.PUBLIC.latest l,"
        + " LATERAL FLATTEN(input => l.items) e";
    private static final String NOT_KEPT = "FULL: the input's rows as the last refresh read them are not kept";

    @TempDir
    Path dir;

    private static List<String> rows(final DatabaseEngine engine, final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final List<String> out = new ArrayList<>();
        for (final Row row : rs.getRows()) {
            out.add(String.valueOf(row.getValues()));
        }
        return out;
    }

    private static DynamicTable table(final DatabaseEngine engine, final String name) {
        return engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getDynamicTable(name);
    }

    private static void write(final DatabaseEngine engine, final int rowId, final String key) {
        engine.executeQuery("INSERT INTO d.PUBLIC.raw SELECT " + rowId + ", '" + key + "', " + rowId * 2
            + ", ARRAY_CONSTRUCT(" + rowId + ", " + (rowId + 1) + ")");
    }

    private static void build(final DatabaseEngine engine) {
        engine.executeQuery("CREATE DATABASE d");
        engine.executeQuery("CREATE TABLE d.PUBLIC.raw (row_id INT, k VARCHAR, v INT, items ARRAY)");
        write(engine, 1, "a");
        write(engine, 2, "a");
        write(engine, 3, "b");
        engine.executeQuery("CREATE DYNAMIC TABLE d.PUBLIC.latest" + OPTIONS + LATEST);
        engine.executeQuery("CREATE DYNAMIC TABLE d.PUBLIC.flat" + OPTIONS + FLAT);
        write(engine, 4, "b");
        write(engine, 5, "c");
        engine.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.flat REFRESH");
        assertEquals("DELTA", table(engine, "LATEST").getLastRefreshPath());
        assertEquals("DELTA", table(engine, "FLAT").getLastRefreshPath());
    }

    private static void assertHoldTheirQueries(final DatabaseEngine engine) {
        assertEquals(rows(engine, LATEST), rows(engine, "SELECT * FROM d.PUBLIC.latest"));
        assertEquals(rows(engine, FLAT), rows(engine, "SELECT * FROM d.PUBLIC.flat"));
    }

    /**
     * After a restart: the rows as they were, a first refresh of the given way, then refreshes by change.
     *
     * @param first the way the first refresh after the restart takes
     */
    private static void assertRefreshesAfterRestart(final DatabaseEngine restarted, final String first) {
        assertHoldTheirQueries(restarted);
        assertEquals("[[2, a, 4], [4, b, 8], [5, c, 10]]",
            String.valueOf(rows(restarted, "SELECT row_id, k, v FROM d.PUBLIC.latest")));
        write(restarted, 6, "a");
        restarted.executeQuery("DELETE FROM d.PUBLIC.raw WHERE row_id = 5");
        restarted.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.flat REFRESH");
        assertEquals(first, table(restarted, "LATEST").getLastRefreshPath());
        assertEquals(first, table(restarted, "FLAT").getLastRefreshPath());
        assertHoldTheirQueries(restarted);
        write(restarted, 7, "d");
        restarted.executeQuery("UPDATE d.PUBLIC.raw SET k = 'e' WHERE row_id = 4");
        restarted.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.flat REFRESH");
        assertEquals("DELTA", table(restarted, "LATEST").getLastRefreshPath());
        assertEquals("DELTA", table(restarted, "FLAT").getLastRefreshPath());
        assertHoldTheirQueries(restarted);
        assertEquals("[[3, b, 6], [4, e, 8], [6, a, 12], [7, d, 14]]",
            String.valueOf(rows(restarted, "SELECT row_id, k, v FROM d.PUBLIC.latest")));
    }

    @Test
    public void anEngineRestoredFromASavedStateRefreshesByChangeFromItsSecondRefresh() throws Exception {
        final DatabaseEngine source = new DatabaseEngine();
        final DatabaseEngine restored = new DatabaseEngine();
        try {
            build(source);
            source.checkpointStateTo(dir.resolve("state"));
            restored.restoreStateFrom(dir.resolve("state"));
            assertRefreshesAfterRestart(restored, NOT_KEPT);
        } finally {
            restored.shutdown();
            source.shutdown();
        }
    }

    @Test
    public void anEngineRecoveredFromItsWriteAheadLogRefreshesByChangeAtOnce() throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine first = new DatabaseEngine(config);
        try {
            build(first);
            assertHoldTheirQueries(first);
        } finally {
            first.shutdown();
        }
        final EngineConfig again = new EngineConfig();
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine recovered = new DatabaseEngine(again);
        try {
            // The log's statements ran again, the refreshes among them: each table read its input as it did before.
            assertRefreshesAfterRestart(recovered, "DELTA");
        } finally {
            recovered.shutdown();
        }
    }
}
