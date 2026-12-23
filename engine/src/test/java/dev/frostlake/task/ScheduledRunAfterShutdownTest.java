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

package dev.frostlake.task;

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.Task;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A task's timer that fires while the engine shuts down, and waits for the engine meanwhile, runs nothing once the
 * shutdown lets go of the engine: the task's statement does not run on an engine whose log is closed, and no run is
 * listed. The shutdown is held in the middle, holding the engine, by holding the log it closes.
 *
 * <p>Engine internals - the scheduler is driven on a thread of the test's own - so the class is embedded-only.
 */
public class ScheduledRunAfterShutdownTest {

    @TempDir
    Path dir;

    @Test
    public void aTimerThatWaitedWhileTheEngineShutDownRunsNothing() throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        final DatabaseEngine engine = new DatabaseEngine(cfg);
        engine.execute("CREATE DATABASE d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE TABLE counter (x INT)");
        engine.execute("INSERT INTO counter VALUES (0)");
        engine.execute("CREATE TASK bump SCHEDULE = '60 MINUTE' AS UPDATE counter SET x = x + 1");
        engine.execute("ALTER TASK bump RESUME");
        final Task task = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getTask("BUMP");
        final String key = TaskScheduler.schedulerKey("D", "PUBLIC", "BUMP");
        final Field walField = DatabaseEngine.class.getDeclaredField("wal");
        walField.setAccessible(true);
        final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
        final Thread shutdown = new Thread(new Runnable() {
            @Override
            public void run() {
                engine.shutdown();
            }
        }, "shutdown");
        final Thread timer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.getTaskScheduler().fireScheduled(key, task);
                } catch (final Throwable failed) {
                    met.set(failed);
                }
            }
        }, "timer");
        synchronized (walField.get(engine)) {
            shutdown.start();
            BlockedThread.await(shutdown, DatabaseEngine.class, "shutDownAlone", null);
            timer.start();
            BlockedThread.await(timer, TaskScheduler.class, "fireScheduled", "executeTask");
        }
        BoundedWait.join(shutdown);
        BoundedWait.join(timer);
        assertNull(met.get(), String.valueOf(met.get()));
        assertEquals(0, task.getExecutionHistory().size(), "no run is listed");
        assertEquals("0", String.valueOf(engine.getStorageEngine().getTableStorage("D.PUBLIC.COUNTER").scan().get(0)
            .getValue(0)));
    }
}
