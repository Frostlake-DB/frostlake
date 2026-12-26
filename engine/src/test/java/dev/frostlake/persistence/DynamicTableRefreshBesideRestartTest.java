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
import dev.frostlake.features.RefreshBesideEngine;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A refresh that computes with the engine let go is no state until it is published: a state saved while it
 * computes holds the table as its refresh before left it, and an engine restored from it refreshes the table from
 * there. An engine that keeps a write-ahead log keeps a refresh as what it published, so there too a refresh lets the
 * engine go while it computes, and a restart finds the rows the refresh left.
 */
public class DynamicTableRefreshBesideRestartTest {

    private static final String OPTIONS = " TARGET_LAG = '1 hour' WAREHOUSE = rb_wh REFRESH_MODE = INCREMENTAL AS ";
    private static final String LATEST_ROWS = "SELECT id, k, v FROM rb_db.public.latest ORDER BY id";

    @TempDir
    Path dir;

    private static void build(final RefreshBesideEngine engine) {
        RefreshBesideEngine.assumeRefreshesAreNotAllChecked();
        engine.say("CREATE TABLE src (id INT, k VARCHAR, v INT)");
        engine.say("INSERT INTO src VALUES (1, 'a', 10), (2, 'a', 20), (3, 'b', 30)");
        engine.say("CREATE DYNAMIC TABLE latest" + OPTIONS + "SELECT id, k, v FROM src QUALIFY 1 = ROW_NUMBER() OVER"
            + " (PARTITION BY k ORDER BY id DESC)");
        engine.say("INSERT INTO src VALUES (4, 'b', 40), (5, 'c', 50)");
    }

    private static List<String> rows(final DatabaseEngine engine, final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final List<String> out = new ArrayList<>();
        for (final Row row : rs.getRows()) {
            out.add(String.valueOf(row.getValues()));
        }
        return out;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStateSavedWhileARefreshComputesHoldsTheRefreshBefore(final boolean parallelWrites)
            throws Exception {
        final RefreshBesideEngine engine = new RefreshBesideEngine(parallelWrites, true);
        final DatabaseEngine restored = new DatabaseEngine();
        try {
            build(engine);
            final AtomicReference<IOException> failed = new AtomicReference<IOException>();
            engine.watch().during("LATEST", new Runnable() {
                @Override
                public void run() {
                    try {
                        engine.concurrent().getEngine().checkpointStateTo(dir.resolve("state"));
                    } catch (final IOException unsaved) {
                        failed.set(unsaved);
                    }
                }
            });
            engine.say("ALTER DYNAMIC TABLE latest REFRESH");
            engine.watch().finish();
            assertNull(failed.get());
            assertEquals(Arrays.asList("computing LATEST", "published LATEST"), engine.watch().events());
            assertEquals("2|a|20 ;; 4|b|40 ;; 5|c|50", engine.say(LATEST_ROWS));
            // The saved state is of the moment the refresh computed: the table as the refresh before left it, and
            // no refresh of it in the history but its creation's.
            restored.restoreStateFrom(dir.resolve("state"));
            assertEquals("[[2, a, 20], [3, b, 30]]", String.valueOf(rows(restored, LATEST_ROWS)));
            assertEquals("[[CREATION]]", String.valueOf(rows(restored, "SELECT refresh_trigger FROM"
                + " TABLE(rb_db.INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY())")));
            restored.executeQuery("ALTER DYNAMIC TABLE rb_db.public.latest REFRESH");
            assertEquals("[[2, a, 20], [4, b, 40], [5, c, 50]]", String.valueOf(rows(restored, LATEST_ROWS)));
        } finally {
            restored.shutdown();
            engine.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anEngineThatKeepsAWriteAheadLogLetsTheEngineGoWhileARefreshComputes(final boolean parallelWrites)
            throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final String[] settings = {EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true",
            EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString()};
        final RefreshBesideEngine first = new RefreshBesideEngine(parallelWrites, true, settings);
        final String before;
        final String history;
        try {
            build(first);
            assertEquals("RB_DB.PUBLIC.LATEST|{\"insertedRows\":2,\"copiedRows\":1,\"deletedRows\":1}|1",
                RefreshBesideEngine.withoutDataTimestamp(first.say("ALTER DYNAMIC TABLE latest REFRESH")));
            first.say("INSERT INTO src VALUES (6, 'a', 60)");
            first.say("ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals(Arrays.asList("computing LATEST", "published LATEST", "computing LATEST",
                "published LATEST"), first.watch().events());
            assertEquals("DELTA", first.table("LATEST").getLastRefreshPath());
            before = first.say("SELECT * FROM latest");
            history = first.say(RefreshBesideEngine.HISTORY);
            assertEquals("4|b|40 ;; 5|c|50 ;; 6|a|60", first.say(LATEST_ROWS));
        } finally {
            first.shutdown();
        }
        final RefreshBesideEngine recovered = new RefreshBesideEngine(parallelWrites, true, settings);
        try {
            assertEquals(before, recovered.say("SELECT * FROM latest"));
            assertEquals(history, recovered.say(RefreshBesideEngine.HISTORY));
            recovered.say("INSERT INTO src VALUES (7, 'b', 70)");
            recovered.say("ALTER DYNAMIC TABLE latest REFRESH");
            assertEquals(Arrays.asList("computing LATEST", "published LATEST"), recovered.watch().events());
            assertEquals("5|c|50 ;; 6|a|60 ;; 7|b|70", recovered.say(LATEST_ROWS));
        } finally {
            recovered.shutdown();
        }
    }
}
