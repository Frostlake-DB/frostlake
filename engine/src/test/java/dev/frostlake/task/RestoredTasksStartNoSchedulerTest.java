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

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.metastore.model.AlertState;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.TaskState;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An engine inside an application that restarts comes back with its tasks and alerts as they were, started ones
 * started, and with no scheduler: whichever kept its state - a snapshot, the write-ahead log whose replay runs their
 * RESUME again, or a checkpoint of it - none of them is armed until the application asks for the scheduler, by {@code
 * tasks.autostart}, {@code startTaskScheduler()} or a RESUME, which arms them all.
 */
public class RestoredTasksStartNoSchedulerTest {

    private static final String TASK = TaskScheduler.schedulerKey("RT_DB", "PUBLIC", "NIGHTLY");
    private static final String ALERT = TaskScheduler.alertKey("RT_DB", "PUBLIC", "WATCH");

    @TempDir
    Path dir;

    private EngineConfig kept(final String by, final String autostart) throws IOException {
        final Path data = dir.resolve("data");
        Files.createDirectories(data.resolve("stages"));
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        if ("snapshot".equals(by)) {
            properties.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        } else {
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        }
        if (autostart != null) {
            properties.setProperty(EngineConfig.PROP_TASKS_AUTOSTART, autostart);
        }
        return new EngineConfig(properties);
    }

    private void build(final String by) throws IOException {
        final DatabaseEngine engine = new DatabaseEngine(kept(by, null));
        try {
            engine.execute("CREATE DATABASE rt_db");
            engine.execute("USE SCHEMA rt_db.public");
            engine.execute("CREATE WAREHOUSE rt_wh");
            engine.execute("CREATE TABLE src (k INT) CHANGE_TRACKING = TRUE");
            engine.execute("CREATE TASK nightly WAREHOUSE = rt_wh SCHEDULE = '60 MINUTE' AS SELECT 1");
            engine.execute("CREATE TASK idle WAREHOUSE = rt_wh SCHEDULE = '60 MINUTE' AS SELECT 1");
            engine.execute("CREATE ALERT watch WAREHOUSE = rt_wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1 FROM src"
                + " WHERE k > 100)) THEN INSERT INTO src VALUES (0)");
            engine.execute("CREATE ALERT rows_come IF (EXISTS (SELECT * FROM src)) THEN INSERT INTO src VALUES (0)");
            engine.execute("ALTER TASK nightly RESUME");
            engine.execute("ALTER ALERT watch RESUME");
            engine.execute("ALTER ALERT rows_come RESUME");
            assertTrue(engine.getTaskScheduler().isScheduled(TASK));
            if ("checkpoint".equals(by)) {
                engine.checkpoint();
            }
        } finally {
            engine.shutdown();
        }
    }

    private static void assertArmed(final DatabaseEngine engine, final boolean armed) {
        final Schema home = engine.getCatalog().getDatabase("RT_DB").getSchema("PUBLIC");
        assertEquals(TaskState.STARTED, home.getTask("NIGHTLY").getState());
        assertEquals(AlertState.STARTED, home.getAlert("WATCH").getState());
        assertEquals(AlertState.STARTED, home.getAlert("ROWS_COME").getState());
        assertEquals(armed, engine.getTaskScheduler().isRunning());
        assertEquals(armed, engine.getTaskScheduler().isScheduled(TASK));
        assertEquals(armed, engine.getTaskScheduler().isScheduled(ALERT));
        assertEquals(armed, home.getAlert("ROWS_COME").getNewDataWatch() != null);
    }

    @ParameterizedTest
    @CsvSource({"snapshot", "log", "checkpoint"})
    public void aRestartArmsNothingUntilTheApplicationAsks(final String by) throws IOException {
        build(by);
        final DatabaseEngine restarted = new DatabaseEngine(kept(by, null));
        try {
            assertArmed(restarted, false);
            assertEquals(0, restarted.getTaskScheduler().mostTimerThreadsStarted(), "no thread of the scheduler");
            restarted.startTaskScheduler();
            assertArmed(restarted, true);
        } finally {
            restarted.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"snapshot", "log", "checkpoint"})
    public void aResumeAfterTheRestartArmsWhatWasStartedBefore(final String by) throws IOException {
        build(by);
        final DatabaseEngine restarted = new DatabaseEngine(kept(by, null));
        try {
            restarted.execute("ALTER TASK rt_db.public.idle RESUME");
            assertArmed(restarted, true);
            assertTrue(restarted.getTaskScheduler().isScheduled(TaskScheduler.schedulerKey("RT_DB", "PUBLIC",
                "IDLE")));
        } finally {
            restarted.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"snapshot", "log", "checkpoint"})
    public void anEngineAskedToStartTheSchedulerArmsThemAsItStarts(final String by) throws IOException {
        build(by);
        final DatabaseEngine restarted = new DatabaseEngine(kept(by, "true"));
        try {
            assertArmed(restarted, true);
        } finally {
            restarted.shutdown();
        }
        final DatabaseEngine keptDown = new DatabaseEngine(kept(by, "false"));
        try {
            assertFalse(keptDown.getTaskScheduler().isRunning());
        } finally {
            keptDown.shutdown();
        }
    }
}
