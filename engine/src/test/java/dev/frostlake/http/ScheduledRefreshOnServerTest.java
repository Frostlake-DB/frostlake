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

package dev.frostlake.http;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.task.TaskScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server of its own process runs what is scheduled from its start: a dynamic table whose target lag is a
 * duration refreshes once the lag has passed, with no task in the catalog and nothing said of a scheduler, and the
 * tasks and alerts a restart restored started are armed again. The configuration the server's command line gives
 * says so unless it sets {@code tasks.autostart} itself; a server made inside an application keeps the
 * configuration the application gave it, where the scheduler stays down until it is asked for.
 *
 * <p>The clients speak to the server over its port; the sweep is run at an instant two hours on, so no case waits
 * for a lag to pass.
 */
public class ScheduledRefreshOnServerTest {

    private static final String SCHEDULED = "SELECT refresh_trigger, refresh_action, state FROM"
        + " TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY(NAME => 'SCHED_DB.PUBLIC.DT'))"
        + " WHERE refresh_trigger = 'SCHEDULED'";

    @TempDir
    Path dir;

    private DatabaseHttpServer server;

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    /** The configuration the server's own process starts with, read from its command line: a port and a file. */
    private EngineConfig ofItsOwnProcess(final String... lines) throws IOException {
        final Path file = dir.resolve("server.properties");
        Files.write(file, String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
        return ServerArguments.parse(new String[] {"0", file.toString()}).config();
    }

    private void serve(final EngineConfig config) throws IOException {
        server = new DatabaseHttpServer(config);
        server.start();
    }

    private TaskScheduler scheduler() {
        return server.getEngine().getEngine().getTaskScheduler();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:frostlake://localhost:" + server.getPort());
    }

    /** A statement's rows over the wire, the cells of a row parted by bars. */
    private static List<String> rows(final Connection connection, final String sql) throws SQLException {
        final List<String> out = new ArrayList<String>();
        try (Statement statement = connection.createStatement()) {
            if (statement.execute(sql)) {
                try (ResultSet rows = statement.getResultSet()) {
                    final int columns = rows.getMetaData().getColumnCount();
                    while (rows.next()) {
                        final StringBuilder line = new StringBuilder();
                        for (int i = 1; i <= columns; i++) {
                            line.append(i == 1 ? "" : "|").append(rows.getString(i));
                        }
                        out.add(line.toString());
                    }
                }
            }
        }
        return out;
    }

    /** A table, a dynamic table over it whose lag is an hour, and a row the dynamic table has not read yet. */
    private static void aDynamicTableBehindItsInput(final Connection connection) throws SQLException {
        for (final String statement : new String[] {
            "CREATE DATABASE sched_db",
            "USE SCHEMA sched_db.public",
            "CREATE WAREHOUSE sched_wh",
            "CREATE TABLE src (k INT)",
            "INSERT INTO src VALUES (1)",
            "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 hour' WAREHOUSE = sched_wh AS SELECT k FROM src",
            "INSERT INTO src VALUES (2)"}) {
            rows(connection, statement);
        }
    }

    /** One round of the scheduler's sweep, two hours from now. */
    private void sweepTwoHoursOn() {
        scheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(2)));
    }

    @Test
    public void aDynamicTableRefreshesOnItsLagWithNoTaskInTheCatalog() throws IOException, SQLException {
        serve(ofItsOwnProcess());
        assertTrue(scheduler().isRunning(), "the server's own process starts the scheduler");
        try (Connection connection = connect()) {
            aDynamicTableBehindItsInput(connection);
            assertEquals(new ArrayList<String>(), rows(connection, "SHOW TASKS IN ACCOUNT"));
            assertEquals(new ArrayList<String>(), rows(connection, SCHEDULED));
            assertEquals(Arrays.asList("1"), rows(connection, "SELECT k FROM dt ORDER BY 1"));
            sweepTwoHoursOn();
            assertEquals(Arrays.asList("SCHEDULED|INCREMENTAL|SUCCEEDED"), rows(connection, SCHEDULED));
            assertEquals(Arrays.asList("1", "2"), rows(connection, "SELECT k FROM dt ORDER BY 1"));
        }
    }

    @Test
    public void aConfigurationThatTurnsTheSchedulerOffKeepsItDownUntilAResume() throws IOException, SQLException {
        final EngineConfig config = ofItsOwnProcess("tasks.autostart=false");
        assertFalse(config.isTaskSchedulerAutoStart());
        serve(config);
        try (Connection connection = connect()) {
            aDynamicTableBehindItsInput(connection);
            assertFalse(scheduler().isRunning(), "the configuration said the scheduler stays down");
            rows(connection, "CREATE TASK nightly WAREHOUSE = sched_wh SCHEDULE = '60 MINUTE' AS SELECT 1");
            rows(connection, "ALTER TASK nightly RESUME");
            assertTrue(scheduler().isRunning(), "a resumed task starts the scheduler, and the sweep with it");
            sweepTwoHoursOn();
            assertEquals(Arrays.asList("SCHEDULED|INCREMENTAL|SUCCEEDED"), rows(connection, SCHEDULED));
        }
    }

    @Test
    public void aConfigurationThatTurnsTheSchedulerOnIsKept() throws IOException {
        final EngineConfig config = ofItsOwnProcess("tasks.autostart=true");
        assertTrue(config.isTaskSchedulerAutoStart());
        serve(config);
        assertTrue(scheduler().isRunning());
    }

    @Test
    public void aServerInsideAnApplicationLeavesTheSchedulerToItsConfiguration() throws IOException, SQLException {
        final Path file = dir.resolve("embedded.properties");
        Files.write(file, "http.port=0".getBytes(StandardCharsets.UTF_8));
        serve(new EngineConfig(file.toString()));
        try (Connection connection = connect()) {
            aDynamicTableBehindItsInput(connection);
            assertFalse(scheduler().isRunning(), "nothing asked for the scheduler");
        }
    }

    /** What keeps the server's state across a restart: the write-ahead log, or a snapshot saved as it stops. */
    private String[] kept(final boolean writeAheadLog) throws IOException {
        final Path data = dir.resolve("data");
        Files.createDirectories(data.resolve("stages"));
        return writeAheadLog
            ? new String[] {"durability.walEnabled=true", "durability.walFile=" + data.resolve("wal.log"),
                "persistence.directory=" + data}
            : new String[] {"persistence.enabled=true", "persistence.autoSave=false",
                "persistence.directory=" + data};
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRestartedServerRefreshesTheDynamicTablesItRestored(final boolean writeAheadLog)
            throws IOException, SQLException {
        final String[] kept = kept(writeAheadLog);
        serve(ofItsOwnProcess(kept));
        try (Connection connection = connect()) {
            aDynamicTableBehindItsInput(connection);
        }
        server.stop();
        serve(ofItsOwnProcess(kept));
        assertTrue(scheduler().isRunning(), "the restarted server starts the scheduler again");
        try (Connection connection = connect()) {
            rows(connection, "USE SCHEMA sched_db.public");
            assertEquals(new ArrayList<String>(), rows(connection, "SHOW TASKS IN ACCOUNT"));
            assertEquals(Arrays.asList("1"), rows(connection, "SELECT k FROM dt ORDER BY 1"));
            sweepTwoHoursOn();
            assertEquals(Arrays.asList("SCHEDULED|INCREMENTAL|SUCCEEDED"), rows(connection, SCHEDULED));
            assertEquals(Arrays.asList("1", "2"), rows(connection, "SELECT k FROM dt ORDER BY 1"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRestartedServerArmsTheTasksAndAlertsThatWereStarted(final boolean writeAheadLog)
            throws IOException, SQLException {
        final String[] kept = kept(writeAheadLog);
        serve(ofItsOwnProcess(kept));
        try (Connection connection = connect()) {
            aDynamicTableBehindItsInput(connection);
            rows(connection, "CREATE TASK nightly WAREHOUSE = sched_wh SCHEDULE = '60 MINUTE' AS SELECT 1");
            rows(connection, "ALTER TASK nightly RESUME");
            rows(connection, "CREATE ALERT watch WAREHOUSE = sched_wh SCHEDULE = '60 MINUTE'"
                + " IF (EXISTS (SELECT 1 FROM src WHERE k > 100)) THEN INSERT INTO src VALUES (0)");
            rows(connection, "ALTER ALERT watch RESUME");
        }
        server.stop();
        serve(ofItsOwnProcess(kept));
        assertTrue(scheduler().isRunning());
        assertTrue(scheduler().isScheduled(TaskScheduler.schedulerKey("SCHED_DB", "PUBLIC", "NIGHTLY")),
            "the task that was started fires on its schedule again");
        assertTrue(scheduler().isScheduled(TaskScheduler.alertKey("SCHED_DB", "PUBLIC", "WATCH")),
            "the alert that was started is evaluated on its schedule again");
    }
}
