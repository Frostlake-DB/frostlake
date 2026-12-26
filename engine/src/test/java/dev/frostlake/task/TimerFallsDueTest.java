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
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.AlertState;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a task's or an alert's timer does when it falls due: the task runs or the alert is evaluated as the schedule's,
 * and the timer is armed for the next time. The test runs the armed timer's own work, so nothing waits for a clock;
 * the class is embedded-only.
 */
public class TimerFallsDueTest {

    private DatabaseEngine engine;
    private TaskScheduler scheduler;

    @TempDir
    private Path saved;

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        scheduler = engine.getTaskScheduler();
        engine.execute("CREATE DATABASE due_db");
        engine.execute("USE SCHEMA due_db.public");
        engine.execute("CREATE TABLE log (what VARCHAR)");
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private static String taskKey(final String name) {
        return TaskScheduler.schedulerKey("DUE_DB", "PUBLIC", name);
    }

    private static String alertKey(final String name) {
        return TaskScheduler.alertKey("DUE_DB", "PUBLIC", name);
    }

    private Schema schema() {
        return engine.getCatalog().getDatabase("DUE_DB").getSchema("PUBLIC");
    }

    private Alert alert(final String name) {
        for (final Alert alert : schema().getAlerts()) {
            if (alert.getName().equals(name)) {
                return alert;
            }
        }
        throw new AssertionError("no alert " + name);
    }

    private List<String> rows(final String sql) {
        final ResultSet answer = engine.executeQuery(sql);
        final List<String> rows = new ArrayList<>();
        for (final Row row : answer.getRows()) {
            rows.add(String.valueOf(row.getValues()));
        }
        return rows;
    }

    private List<String> logged() {
        return rows("SELECT what FROM log ORDER BY what");
    }

    @Test
    public void aCronTaskRunsAndIsArmedForItsNextInstant() {
        engine.execute("CREATE TASK tk SCHEDULE = 'USING CRON 0 0 1 1 * UTC' AS INSERT INTO log VALUES ('ran')");
        engine.execute("ALTER TASK tk RESUME");
        final Task task = schema().getTask("TK");
        final Instant due = task.getNextRunTime();
        task.setNextRunTime(null);
        scheduler.fallDue(taskKey("TK"));
        assertEquals(Arrays.asList("[ran]"), logged());
        assertTrue(scheduler.isScheduled(taskKey("TK")));
        assertEquals(due, task.getNextRunTime());
        scheduler.fallDue(taskKey("TK"));
        assertEquals(Arrays.asList("[ran]", "[ran]"), logged(), "the timer armed again runs the task again");
    }

    @Test
    public void aCronTaskSuspendedByItsRunIsNotArmedAgain() {
        engine.execute("CREATE TASK tk SCHEDULE = 'USING CRON 0 0 1 1 * UTC' AS ALTER TASK tk SUSPEND");
        engine.execute("ALTER TASK tk RESUME");
        scheduler.fallDue(taskKey("TK"));
        assertFalse(scheduler.isScheduled(taskKey("TK")));
    }

    @Test
    public void anIntervalTasksNextRunMovesWithEachRun() {
        engine.execute("CREATE TASK tk SCHEDULE = '60 MINUTE' AS INSERT INTO log VALUES ('ran')");
        engine.execute("ALTER TASK tk RESUME");
        final Task task = schema().getTask("TK");
        task.setNextRunTime(Instant.EPOCH);
        final Instant before = Instant.now();
        scheduler.fallDue(taskKey("TK"));
        final Instant after = Instant.now();
        assertEquals(Arrays.asList("[ran]"), logged());
        final Instant next = task.getNextRunTime();
        assertFalse(next.isBefore(before.plus(Duration.ofHours(1))), String.valueOf(next));
        assertFalse(next.isAfter(after.plus(Duration.ofHours(1))), String.valueOf(next));
    }

    @Test
    public void aRunOfATaskStillRunningIsSkipped() {
        engine.execute("CREATE TASK tk SCHEDULE = '60 MINUTE' AS EXECUTE TASK tk");
        engine.execute("ALTER TASK tk RESUME");
        scheduler.fallDue(taskKey("TK"));
        assertEquals(1, schema().getTask("TK").getExecutionHistory().size());
    }

    @Test
    public void aScheduledAlertIsEvaluated() {
        engine.execute("CREATE ALERT iv WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN "
            + "INSERT INTO log VALUES ('interval')");
        engine.execute("CREATE ALERT cr WAREHOUSE = COMPUTE_WH SCHEDULE = 'USING CRON 0 0 1 1 * UTC' IF (EXISTS "
            + "(SELECT 1)) THEN INSERT INTO log VALUES ('cron')");
        engine.execute("ALTER ALERT iv RESUME");
        engine.execute("ALTER ALERT cr RESUME");
        scheduler.fallDue(alertKey("IV"));
        scheduler.fallDue(alertKey("CR"));
        assertEquals(Arrays.asList("[cron]", "[interval]"), logged());
        assertEquals(Arrays.asList("[CR, TRIGGERED, SCHEDULE]", "[IV, TRIGGERED, SCHEDULE]"),
            rows("SELECT name, state, scheduled_from FROM TABLE(INFORMATION_SCHEMA.ALERT_HISTORY()) "
                + "WHERE state <> 'SCHEDULED' ORDER BY name"));
        assertTrue(scheduler.isScheduled(alertKey("CR")));
        scheduler.fallDue(alertKey("CR"));
        assertEquals(Arrays.asList("[cron]", "[cron]", "[interval]"), logged());
    }

    @Test
    public void onlyFailuresInARowSuspendAnAlert() {
        engine.execute("CREATE TABLE divisor (d INT)");
        engine.execute("INSERT INTO divisor VALUES (0)");
        engine.execute("CREATE ALERT al WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' SUSPEND_ALERT_AFTER_NUM_FAILURES "
            + "= 2 IF (EXISTS (SELECT 1 / d FROM divisor)) THEN INSERT INTO log VALUES ('ran')");
        engine.execute("ALTER ALERT al RESUME");
        scheduler.fallDue(alertKey("AL"));
        engine.execute("UPDATE divisor SET d = 1");
        scheduler.fallDue(alertKey("AL"));
        engine.execute("UPDATE divisor SET d = 0");
        scheduler.fallDue(alertKey("AL"));
        assertEquals(AlertState.STARTED, alert("AL").getState());
        scheduler.fallDue(alertKey("AL"));
        assertEquals(AlertState.SUSPENDED, alert("AL").getState());
        assertFalse(scheduler.isScheduled(alertKey("AL")));
        assertEquals(Arrays.asList("[CONDITION_FAILED, false]", "[TRIGGERED, false]", "[CONDITION_FAILED, false]",
            "[CONDITION_FAILED, true]"), rows("SELECT state, was_auto_suspended FROM "
                + "TABLE(INFORMATION_SCHEMA.ALERT_HISTORY()) ORDER BY scheduled_time"));
    }

    @Test
    public void aStartArmsTheAlertsRestoredAsStarted() throws Exception {
        engine.execute("CREATE TABLE src (a INT) CHANGE_TRACKING = TRUE");
        engine.execute("CREATE ALERT sched WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1)) THEN "
            + "INSERT INTO log VALUES ('scheduled')");
        engine.execute("CREATE ALERT fresh WAREHOUSE = COMPUTE_WH IF (EXISTS (SELECT * FROM src)) THEN "
            + "INSERT INTO log VALUES ('new data')");
        engine.execute("ALTER ALERT sched RESUME");
        engine.execute("ALTER ALERT fresh RESUME");
        engine.checkpointStateTo(saved);
        final DatabaseEngine first = engine;
        engine = new DatabaseEngine();
        first.shutdown();
        scheduler = engine.getTaskScheduler();
        engine.restoreStateFrom(saved);
        assertFalse(scheduler.isScheduled(alertKey("SCHED")));
        engine.startTaskScheduler();
        assertTrue(scheduler.isScheduled(alertKey("SCHED")));
        engine.execute("USE SCHEMA due_db.public");
        scheduler.fallDue(alertKey("SCHED"));
        engine.execute("INSERT INTO src VALUES (1)");
        scheduler.sweepNewDataAlerts();
        assertEquals(Arrays.asList("[new data]", "[scheduled]"), logged());
    }

    @Test
    public void aTaskNamedWithADotRunsItsGraph() {
        engine.execute("CREATE TASK \"a.b\" SCHEDULE = '60 MINUTE' AS SELECT SYSTEM$SET_RETURN_VALUE('of the root')");
        engine.execute("CREATE TASK \"c.d\" AFTER \"a.b\" AS INSERT INTO log SELECT '2 child '"
            + " || SYSTEM$GET_PREDECESSOR_RETURN_VALUE()");
        engine.execute("CREATE TASK \"e.f\" FINALIZE = \"a.b\" AS INSERT INTO log VALUES ('3 finalizer')");
        engine.execute("ALTER TASK \"e.f\" RESUME");
        engine.execute("ALTER TASK \"c.d\" RESUME");
        engine.execute("EXECUTE TASK \"a.b\"");
        assertEquals(Arrays.asList("[2 child of the root]", "[3 finalizer]"), logged());
        engine.execute("ALTER TASK \"a.b\" RESUME");
        scheduler.fallDue(taskKey("a.b"));
        assertEquals(4, logged().size());
        engine.execute("ALTER TASK \"a.b\" SUSPEND");
        assertFalse(scheduler.isScheduled(taskKey("a.b")));
    }

    @Test
    public void tasksWhoseNamesDifferInCaseHaveTimersOfTheirOwn() {
        engine.execute("CREATE TASK kid SCHEDULE = '60 MINUTE' AS INSERT INTO log VALUES ('upper')");
        engine.execute("CREATE TASK \"kid\" SCHEDULE = '60 MINUTE' AS INSERT INTO log VALUES ('lower')");
        engine.execute("ALTER TASK kid RESUME");
        engine.execute("ALTER TASK \"kid\" RESUME");
        scheduler.fallDue(taskKey("KID"));
        scheduler.fallDue(taskKey("kid"));
        assertEquals(Arrays.asList("[lower]", "[upper]"), logged());
    }
}
