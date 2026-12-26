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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An engine inside an application starts no scheduler for its dynamic tables: creating one whose target lag is a
 * duration, suspending, resuming and refreshing it, and restoring it after a restart leave the scheduler down and
 * start none of its threads. Such a table refreshes on its lag once the application has asked for the scheduler -
 * {@code tasks.autostart}, {@code startTaskScheduler()} - or a task or an alert was resumed.
 */
public class EmbeddedDynamicTablesStartNoSchedulerTest {

    private static final String SCHEDULED = "SELECT COUNT(*) FROM"
        + " TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'NST_DB.PUBLIC.DT'))"
        + " WHERE refresh_trigger = 'SCHEDULED'";

    @TempDir
    Path dir;

    private static void aDynamicTableAtWork(final DatabaseEngine engine) {
        aDynamicTableAtWork(engine, "1 minute");
    }

    private static void aDynamicTableAtWork(final DatabaseEngine engine, final String lag) {
        engine.execute("CREATE DATABASE nst_db");
        engine.execute("USE SCHEMA nst_db.public");
        engine.execute("CREATE WAREHOUSE nst_wh");
        engine.execute("CREATE TABLE src (k INT)");
        engine.execute("INSERT INTO src VALUES (1)");
        engine.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '" + lag + "' WAREHOUSE = nst_wh AS SELECT k FROM src");
        engine.execute("ALTER DYNAMIC TABLE dt SUSPEND");
        engine.execute("ALTER DYNAMIC TABLE dt RESUME");
        engine.execute("INSERT INTO src VALUES (2)");
        engine.execute("ALTER DYNAMIC TABLE dt REFRESH");
    }

    private static void requireNoScheduler(final DatabaseEngine engine) {
        assertFalse(engine.getTaskScheduler().isRunning(), "nothing asked for the scheduler");
        assertEquals(0, engine.getTaskScheduler().mostTimerThreadsStarted(), "no thread of the scheduler started");
    }

    private static String one(final DatabaseEngine engine, final String sql) {
        return String.valueOf(engine.executeQuery(sql).getRows().get(0).getValue(0));
    }

    @Test
    public void aDynamicTableStartsNoScheduler() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            aDynamicTableAtWork(engine);
            requireNoScheduler(engine);
        } finally {
            engine.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDynamicTableOfAnEngineSharedBySessionsStartsNoScheduler(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final ConcurrentDatabaseEngine concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        try {
            final SessionContext session = concurrent.createSession();
            concurrent.execute("CREATE DATABASE nst_db", session);
            concurrent.execute("USE SCHEMA nst_db.public", session);
            concurrent.execute("CREATE WAREHOUSE nst_wh", session);
            concurrent.execute("CREATE TABLE src (k INT)", session);
            concurrent.execute("CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = nst_wh AS SELECT k"
                + " FROM src", session);
            concurrent.execute("ALTER DYNAMIC TABLE dt REFRESH", session);
            requireNoScheduler(concurrent.getEngine());
        } finally {
            concurrent.shutdown();
        }
    }

    /** What keeps an engine's state across a restart: the write-ahead log, or a snapshot saved as it shuts down. */
    private EngineConfig kept(final boolean writeAheadLog) throws IOException {
        final Path data = dir.resolve("data");
        Files.createDirectories(data.resolve("stages"));
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, data.toString());
        if (writeAheadLog) {
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, data.resolve("wal.log").toString());
        } else {
            properties.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_PERSISTENCE_AUTO_SAVE, "false");
        }
        return new EngineConfig(properties);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRestoredDynamicTableStartsNoScheduler(final boolean writeAheadLog) throws IOException {
        final DatabaseEngine first = new DatabaseEngine(kept(writeAheadLog));
        try {
            aDynamicTableAtWork(first);
            requireNoScheduler(first);
        } finally {
            first.shutdown();
        }
        final DatabaseEngine restarted = new DatabaseEngine(kept(writeAheadLog));
        try {
            assertEquals("2", one(restarted, "SELECT COUNT(*) FROM nst_db.public.dt"));
            requireNoScheduler(restarted);
        } finally {
            restarted.shutdown();
        }
    }

    @Test
    public void theSchedulerAnApplicationAsksForRefreshesTheTable() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_TASKS_AUTOSTART, "true");
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        try {
            assertTrue(engine.getTaskScheduler().isRunning());
            // An hour's lag, judged two hours on: the running scheduler's own rounds find nothing due meanwhile.
            aDynamicTableAtWork(engine, "1 hour");
            engine.execute("INSERT INTO src VALUES (3)");
            assertEquals("0", one(engine, SCHEDULED));
            engine.getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(2)));
            assertEquals("1", one(engine, SCHEDULED));
            assertEquals("3", one(engine, "SELECT COUNT(*) FROM dt"));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    public void aResumedAlertStartsTheSchedulerAsAResumedTaskDoes() {
        final DatabaseEngine engine = new DatabaseEngine();
        try {
            aDynamicTableAtWork(engine);
            engine.execute("CREATE ALERT watch WAREHOUSE = nst_wh SCHEDULE = '60 MINUTE'"
                + " IF (EXISTS (SELECT 1 FROM src WHERE k > 100)) THEN INSERT INTO src VALUES (0)");
            requireNoScheduler(engine);
            engine.execute("ALTER ALERT watch RESUME");
            assertTrue(engine.getTaskScheduler().isRunning(), "a resumed alert starts the scheduler");
        } finally {
            engine.shutdown();
        }
    }
}
