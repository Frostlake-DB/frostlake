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
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An engine that shares stored cell values, saved and restored and recovered from its write-ahead log: it answers
 * what it answered, what an engine that does not share them answers, and the rows it stores again share their
 * cells; a state saved by either kind of engine is read by the other.
 */
public class SharedCellsAfterRestartTest {

    private static final String[] QUERIES = {
        "SELECT * FROM d.PUBLIC.t WHERE id % 211 = 0 ORDER BY id",
        "SELECT state, seen, amount, COUNT(*), MIN(id) FROM d.PUBLIC.t GROUP BY 1, 2, 3 ORDER BY 1, 2, 3",
        "SELECT state, seen, COUNT(*) FROM d.PUBLIC.dt WHERE seen >= '2024-01-01 02:00:00' GROUP BY 1, 2 ORDER BY 1, 2",
        "SELECT COUNT(*), HASH_AGG(*) FROM d.PUBLIC.t",
        "SELECT COUNT(*), HASH_AGG(*) FROM d.PUBLIC.dt",
        "SELECT id, state, METADATA$ACTION FROM d.PUBLIC.s WHERE id % 97 = 0 ORDER BY id, 3"};

    @TempDir
    Path dir;

    private static EngineConfig config(final boolean sharedCells) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_STORAGE_SHARED_CELLS, String.valueOf(sharedCells));
        return config;
    }

    private static void build(final DatabaseEngine engine) {
        engine.executeQuery("CREATE DATABASE d");
        engine.executeQuery("CREATE TABLE d.PUBLIC.t (id INT, state VARCHAR, seen TIMESTAMP_NTZ, amount NUMBER(10,2),"
            + " doc VARIANT)");
        engine.executeQuery("CREATE STREAM d.PUBLIC.s ON TABLE d.PUBLIC.t");
        engine.executeQuery("INSERT INTO d.PUBLIC.t SELECT SEQ4(), IFF(SEQ4() % 3 = 0, 'ACTIVE', 'INACTIVE'),"
            + " DATEADD('hour', SEQ4() % 4, '2024-01-01'::TIMESTAMP_NTZ), (SEQ4() % 5) / 4,"
            + " PARSE_JSON('{\"k\":' || SEQ4() % 2 || '}') FROM TABLE(GENERATOR(ROWCOUNT => 4000))");
        engine.executeQuery("UPDATE d.PUBLIC.t SET state = 'ACTIVE', amount = 0.25 WHERE id % 10 = 1");
        engine.executeQuery("DELETE FROM d.PUBLIC.t WHERE id % 17 = 3");
        engine.executeQuery("CREATE DYNAMIC TABLE d.PUBLIC.dt TARGET_LAG = '1 hour' WAREHOUSE = COMPUTE_WH"
            + " AS SELECT id, LOWER(state) AS state, seen, doc FROM d.PUBLIC.t");
    }

    private static String answers(final DatabaseEngine engine) {
        final StringBuilder out = new StringBuilder();
        for (final String sql : QUERIES) {
            final ResultSet rows = engine.executeQuery(sql);
            for (final Row row : rows.getRows()) {
                for (final Object value : row.getValues()) {
                    out.append(value == null ? "NULL" : value.getClass().getSimpleName() + ":" + value).append('|');
                }
                out.append(' ');
            }
            out.append('\n');
        }
        return out.toString();
    }

    /** How many objects the stored rows of the table hold in a column. */
    private static int objects(final DatabaseEngine engine, final int column) {
        final Map<Object, Boolean> objects = new IdentityHashMap<Object, Boolean>();
        for (final Row row : engine.getStorageEngine().getTableStorage("D.PUBLIC.T").scan()) {
            objects.put(row.getValue(column), Boolean.TRUE);
        }
        return objects.size();
    }

    private String expected() {
        final DatabaseEngine plain = new DatabaseEngine(config(false));
        try {
            build(plain);
            return answers(plain);
        } finally {
            plain.shutdown();
        }
    }

    @Test
    public void anEngineRestoredFromASavedStateAnswersTheSameAndSharesTheCellsItStoresAgain() throws Exception {
        final String expected = expected();
        final DatabaseEngine source = new DatabaseEngine(config(true));
        final DatabaseEngine restored = new DatabaseEngine(config(true));
        final DatabaseEngine plain = new DatabaseEngine(config(false));
        try {
            build(source);
            assertEquals(expected, answers(source));
            assertEquals(4, objects(source, 2));
            source.checkpointStateTo(dir.resolve("state"));
            restored.restoreStateFrom(dir.resolve("state"));
            assertEquals(expected, answers(restored));
            assertEquals(2, objects(restored, 1));
            assertEquals(4, objects(restored, 2));
            assertEquals(5, objects(restored, 3));
            // A state an engine that shares cells saved is read by one that does not, and the other way round.
            plain.restoreStateFrom(dir.resolve("state"));
            assertEquals(expected, answers(plain));
            plain.executeQuery("UPDATE d.PUBLIC.t SET seen = '2024-01-01 03:00:00' WHERE id % 2 = 0");
            restored.executeQuery("UPDATE d.PUBLIC.t SET seen = '2024-01-01 03:00:00' WHERE id % 2 = 0");
            plain.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.dt REFRESH");
            restored.executeQuery("ALTER DYNAMIC TABLE d.PUBLIC.dt REFRESH");
            assertEquals(answers(plain), answers(restored));
            plain.checkpointStateTo(dir.resolve("plain"));
            final DatabaseEngine again = new DatabaseEngine(config(true));
            try {
                again.restoreStateFrom(dir.resolve("plain"));
                assertEquals(answers(plain), answers(again));
                // The rows of even ids were all set to the one time the rows of odd ids hold too.
                assertEquals(2, objects(again, 2));
            } finally {
                again.shutdown();
            }
        } finally {
            plain.shutdown();
            restored.shutdown();
            source.shutdown();
        }
    }

    @Test
    public void anEngineRecoveredFromItsWriteAheadLogAnswersTheSameAndSharesTheCellsItStoresAgain()
            throws Exception {
        final String expected = expected();
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig config = config(true);
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine first = new DatabaseEngine(config);
        try {
            build(first);
            assertEquals(expected, answers(first));
        } finally {
            first.shutdown();
        }
        final EngineConfig again = config(true);
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        again.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine recovered = new DatabaseEngine(again);
        try {
            assertEquals(expected, answers(recovered));
            assertEquals(2, objects(recovered, 1));
            assertEquals(4, objects(recovered, 2));
        } finally {
            recovered.shutdown();
        }
    }
}
