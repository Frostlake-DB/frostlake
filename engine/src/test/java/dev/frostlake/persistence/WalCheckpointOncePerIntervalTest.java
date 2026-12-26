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

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * One checkpoint interval is paid with one checkpoint: when two sessions' queries end at once and each finds the
 * interval reached, the one that gets the engine second finds the checkpoint written and writes no other.
 */
public class WalCheckpointOncePerIntervalTest {

    @TempDir
    Path dir;

    private ConcurrentDatabaseEngine engine;

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private EngineConfig walConfig() {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        cfg.setProperty(EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL, "3");
        // Queries hold the data, so each may write the checkpoint as it ends: where sessions compute beside each
        // other a query leaves it to the next statement that holds the engine alone, and none write it at once.
        cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "false");
        return cfg;
    }

    /** The snapshots kept beside the log. */
    private List<String> checkpoints() throws IOException {
        final List<String> names = new ArrayList<String>();
        final Path kept = dir.resolve("wal-checkpoints");
        if (Files.isDirectory(kept)) {
            try (DirectoryStream<Path> listed = Files.newDirectoryStream(kept, "cp-*")) {
                for (final Path entry : listed) {
                    names.add(entry.getFileName().toString());
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    /** Starts a query of a session of its own on a thread of its own. */
    private Thread query(final String name, final String sql, final AtomicReference<Throwable> met) {
        final SessionContext session = engine.createSession();
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.executeQuery(sql, session);
                } catch (final Throwable raised) {
                    met.set(raised);
                }
            }
        }, name);
        thread.start();
        return thread;
    }

    @Test
    public void twoQueriesThatEndAtOnceWriteOneCheckpoint() throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        engine = new ConcurrentDatabaseEngine(walConfig());
        final SessionContext setup = engine.createSession();
        engine.execute("CREATE DATABASE d", setup);
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", setup);
        engine.getEngine().checkpoint();
        final List<String> before = checkpoints();
        assertEquals(1, before.size(), String.valueOf(before));
        final long last = Long.parseLong(before.get(0).substring("cp-".length()));
        // The interval's own checkpoint cannot be written: a file stands where its snapshot's directory goes. The
        // interval stays reached for the statements that end next.
        final Path inTheWay = dir.resolve("wal-checkpoints").resolve("cp-" + (last + 1));
        Files.write(inTheWay, new byte[] {1});
        for (int i = 1; i <= 3; i++) {
            engine.execute("INSERT INTO d.PUBLIC.t VALUES (" + i + ")", setup);
        }
        assertEquals(Arrays.asList("cp-" + last, "cp-" + (last + 1)), checkpoints());
        assertEquals(1L, Files.size(inTheWay), "the checkpoint was not written");
        Files.delete(inTheWay);

        final AtomicReference<Throwable> firstMet = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> secondMet = new AtomicReference<Throwable>();
        final Thread first;
        final Thread second;
        // The engine's monitor is held: both queries end, each finds the interval reached, and each waits to write
        // the checkpoint.
        synchronized (engine.getEngine()) {
            first = query("first", "SELECT COUNT(*) FROM d.PUBLIC.t", firstMet);
            BlockedThread.await(first, DatabaseEngine.class, "checkpoint", "checkpointAlone");
            second = query("second", "SELECT SUM(i) FROM d.PUBLIC.t", secondMet);
            BlockedThread.await(second, DatabaseEngine.class, "checkpoint", "checkpointAlone");
        }
        BoundedWait.join(first);
        BoundedWait.join(second);
        assertNull(firstMet.get(), String.valueOf(firstMet.get()));
        assertNull(secondMet.get(), String.valueOf(secondMet.get()));
        assertEquals(Arrays.asList("cp-" + (last + 2)), checkpoints(), "one checkpoint for the one interval");
        // The next interval is counted from that checkpoint.
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (4)", setup);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (5)", setup);
        assertEquals(Arrays.asList("cp-" + (last + 2)), checkpoints());
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (6)", setup);
        assertEquals(Arrays.asList("cp-" + (last + 3)), checkpoints());
    }
}
