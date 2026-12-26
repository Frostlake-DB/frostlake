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
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.AlertExecution;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.TaskExecution;
import dev.frostlake.persistence.WriteAheadLog;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On an engine that keeps a write-ahead log a task's run and an alert's evaluation are logged by the statements they
 * ran and by what they left in the history, and write no checkpoint: a restart after a crash - a copy of the data
 * directory of the running engine - brings back the rows, the values they drew and the times they read, the history and
 * the state of every task and alert, and runs no body again.
 */
public class RunsLoggedByStatementTest {

    @TempDir
    Path dir;

    private final List<ConcurrentDatabaseEngine> running = new ArrayList<ConcurrentDatabaseEngine>();
    private Path data;
    private boolean parallelWrites;
    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private int crashes;

    @AfterEach
    public void tearDown() {
        for (final ConcurrentDatabaseEngine each : running) {
            each.shutdown();
        }
    }

    private ConcurrentDatabaseEngine open(final Path directory) {
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_DATA_DIRECTORY, directory.toString());
        settings.setProperty(EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL, "0");
        settings.setProperty("concurrency.parallelWrites", String.valueOf(parallelWrites));
        final ConcurrentDatabaseEngine opened = new ConcurrentDatabaseEngine(new EngineConfig(settings));
        running.add(opened);
        return opened;
    }

    private void start(final boolean parallel, final String... statements) throws Exception {
        parallelWrites = parallel;
        data = dir.resolve("data");
        engine = open(data);
        session = engine.getOrCreateSession("one");
        run("CREATE DATABASE d", "USE SCHEMA d.PUBLIC", "CREATE WAREHOUSE wh", "CREATE TABLE t (i INT, v VARCHAR)");
        run(statements);
    }

    private void run(final String... statements) throws Exception {
        for (final String sql : statements) {
            engine.execute(sql, session);
        }
    }

    private static Schema home(final DatabaseEngine of) {
        return of.getCatalog().getDatabase("D").getSchema("PUBLIC");
    }

    /** Runs a task as its timer does. */
    private void fire(final String task) {
        engine.getEngine().getTaskScheduler().executeTaskNow("D.PUBLIC." + task, home(engine.getEngine()).getTask(task));
    }

    /** Evaluates an alert as its timer does. */
    private void evaluate(final String alert) {
        engine.getEngine().getTaskScheduler().evaluateScheduled(TaskScheduler.alertKey("D", "PUBLIC", alert), "D",
            "PUBLIC", home(engine.getEngine()).getAlert(alert));
    }

    private static void copy(final Path from, final Path to) throws IOException {
        Files.createDirectories(to);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(from)) {
            for (final Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    copy(entry, to.resolve(entry.getFileName().toString()));
                } else {
                    Files.copy(entry, to.resolve(entry.getFileName().toString()));
                }
            }
        }
    }

    /** The engine that starts on what a crash now would leave. */
    private DatabaseEngine afterACrash() throws IOException {
        final Path crashed = dir.resolve("crash" + ++crashes);
        copy(data, crashed);
        final DatabaseEngine restarted = open(crashed).getEngine();
        assertEquals("[]", restarted.getWalReplayFailures().toString());
        return restarted;
    }

    private static String rows(final DatabaseEngine of, final String sql) {
        final StringBuilder told = new StringBuilder();
        for (final Row row : of.executeQuery(sql).getRows()) {
            told.append(told.length() == 0 ? "" : " | ").append(row.getValues());
        }
        return told.toString();
    }

    /** Everything a run may leave: the tables' rows, and each task's and alert's state and history. */
    private static String left(final DatabaseEngine of) {
        final StringBuilder told = new StringBuilder(rows(of, "SELECT * FROM d.PUBLIC.t ORDER BY i, v"));
        for (final Task task : home(of).getTasks()) {
            told.append("\n").append(task.getName()).append(' ').append(task.getState()).append(' ')
                .append(task.getLastReturnValue()).append(' ').append(task.getFailureCount());
            for (final TaskExecution run : task.getExecutionHistory()) {
                told.append("\n  ").append(run.getState()).append(' ').append(run.getScheduledInstant()).append(' ')
                    .append(run.getStartInstant()).append(' ').append(run.getEndInstant()).append(' ')
                    .append(run.getErrorMessage()).append(' ').append(run.getRowsAffected()).append(' ')
                    .append(run.getScheduledFrom()).append(' ').append(run.getAttempt()).append(' ')
                    .append(run.getQueryId()).append(' ').append(run.getReturnValue()).append(' ')
                    .append(run.isAutoSuspended()).append(' ').append(run.getConfig());
            }
        }
        for (final Alert alert : home(of).getAlerts()) {
            told.append("\n").append(alert.getName()).append(' ').append(alert.getState()).append(' ')
                .append(alert.getConsecutiveFailures()).append(' ').append(alert.getWasAutoSuspended());
            for (final AlertExecution run : alert.getHistory()) {
                told.append("\n  ").append(run.getState()).append(' ').append(run.getScheduledTime()).append(' ')
                    .append(run.getCompletedTime()).append(' ').append(run.getErrorMessage()).append(' ')
                    .append(run.getScheduledFrom()).append(' ').append(run.getActionQueryId());
            }
        }
        return told.toString();
    }

    private boolean checkpointed() {
        return Files.exists(data.resolve("wal-checkpoints"));
    }

    /** What a crash now leaves equals what the running engine holds, and no checkpoint made it so. */
    private DatabaseEngine assertKeptByTheLog() throws IOException {
        assertFalse(checkpointed(), "a run writes no checkpoint");
        final DatabaseEngine restarted = afterACrash();
        assertEquals(left(engine.getEngine()), left(restarted));
        return restarted;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledRunIsKeptByWhatItRan(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS INSERT INTO t SELECT COUNT(*),"
            + " 'run' FROM t", "ALTER TASK k RESUME");
        fire("K");
        run("INSERT INTO t VALUES (10, 'between')");
        fire("K");
        assertEquals("[0, run] | [2, run] | [10, between]", rows(engine.getEngine(), "SELECT * FROM d.PUBLIC.t ORDER BY i"));
        final DatabaseEngine restarted = assertKeptByTheLog();
        assertFalse(restarted.getTaskScheduler().isRunning(), "a replay starts no scheduler");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamASkippedRunsConditionReboundComesBackAsItWasBound(final boolean parallel) throws Exception {
        start(parallel, "CREATE TABLE b (i INT)", "CREATE VIEW w AS SELECT i FROM b", "CREATE STREAM ws ON VIEW w",
            "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' WHEN SYSTEM$STREAM_HAS_DATA('d.PUBLIC.ws')"
                + " AS INSERT INTO t SELECT i, 'run' FROM ws", "ALTER TASK k RESUME",
            "DROP TABLE b", "CREATE TABLE b (i INT)");
        fire("K");
        run("INSERT INTO b VALUES (4)");
        assertEquals("", rows(engine.getEngine(), "SELECT * FROM d.PUBLIC.t"));
        final DatabaseEngine restarted = afterACrash();
        final String read = "SELECT i FROM d.PUBLIC.ws";
        assertEquals("[4]", rows(engine.getEngine(), read));
        assertEquals("[4]", rows(restarted, read));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void whatABodyDrawsAndReadsComesBack(final boolean parallel) throws Exception {
        start(parallel, "CREATE SEQUENCE q", "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS BEGIN"
            + " INSERT INTO t SELECT q.NEXTVAL, UUID_STRING() || RANDOM() || CURRENT_TIMESTAMP()::VARCHAR;"
            + " SELECT SYSTEM$WAIT(5, 'MILLISECONDS');"
            + " LET n INT := (SELECT MAX(i) + 100 FROM t);"
            + " INSERT INTO t SELECT :n, UUID_STRING() || RANDOM() || CURRENT_TIMESTAMP()::VARCHAR;"
            + " INSERT INTO t SELECT q.NEXTVAL, CURRENT_USER() || CURRENT_ROLE() || SYSTEM$CURRENT_USER_TASK_NAME();"
            + " END");
        fire("K");
        run("EXECUTE TASK k");
        final DatabaseEngine restarted = assertKeptByTheLog();
        assertEquals(rows(engine.getEngine(), "SELECT d.PUBLIC.q.NEXTVAL"),
            rows(restarted, "SELECT d.PUBLIC.q.NEXTVAL"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aGraphsRunIsKeptTaskByTask(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK root WAREHOUSE = wh SCHEDULE = '60 MINUTE' CONFIG = '{\"a\": \"b\"}' AS BEGIN"
            + " INSERT INTO t VALUES (1, 'root'); CALL SYSTEM$SET_RETURN_VALUE('from root'); END",
            "CREATE TASK child WAREHOUSE = wh AFTER root AS INSERT INTO t SELECT 2,"
            + " SYSTEM$GET_PREDECESSOR_RETURN_VALUE() || SYSTEM$GET_TASK_GRAPH_CONFIG('a')",
            "CREATE TASK other WAREHOUSE = wh AFTER root AS SELECT SYSTEM$SET_RETURN_VALUE('other')",
            "CREATE TASK skipped WAREHOUSE = wh AFTER other WHEN 1 = 2 AS INSERT INTO t VALUES (9, 'never')",
            "CREATE TASK last WAREHOUSE = wh FINALIZE = root AS INSERT INTO t VALUES (3, 'last')",
            "ALTER TASK child RESUME", "ALTER TASK other RESUME", "ALTER TASK skipped RESUME",
            "ALTER TASK last RESUME");
        fire("ROOT");
        assertEquals("[1, root] | [2, from rootb] | [3, last]", rows(engine.getEngine(), "SELECT * FROM d.PUBLIC.t ORDER BY i"));
        assertKeptByTheLog();
        run("EXECUTE TASK root USING CONFIG = '{\"a\": \"c\"}'");
        assertKeptByTheLog();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void failedRunsRetriesAndTheSuspensionComeBack(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' SUSPEND_TASK_AFTER_NUM_FAILURES = 2"
            + " TASK_AUTO_RETRY_ATTEMPTS = 1 AS BEGIN INSERT INTO t VALUES (1, 'before'); SELECT 1/0; END",
            "ALTER TASK k RESUME");
        fire("K");
        assertEquals("[4]", rows(engine.getEngine(), "SELECT COUNT(*) * 2 FROM d.PUBLIC.t"), "a run and its retry");
        final DatabaseEngine once = assertKeptByTheLog();
        assertEquals("STARTED", String.valueOf(home(once).getTask("K").getState()));
        fire("K");
        final DatabaseEngine twice = assertKeptByTheLog();
        assertEquals("SUSPENDED", String.valueOf(home(twice).getTask("K").getState()));
        run("CREATE OR REPLACE TABLE ok (i INT)", "ALTER TASK k MODIFY AS INSERT INTO t VALUES (5, 'mended')",
            "EXECUTE TASK k RETRY LAST");
        assertKeptByTheLog();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamABodyConsumesStaysConsumed(final boolean parallel) throws Exception {
        start(parallel, "CREATE TABLE src (i INT)", "CREATE STREAM s ON TABLE src",
            "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' WHEN SYSTEM$STREAM_HAS_DATA('S') AS"
            + " INSERT INTO t SELECT i, METADATA$ACTION FROM s");
        fire("K");
        run("INSERT INTO src VALUES (1), (2)");
        fire("K");
        fire("K");
        run("INSERT INTO src VALUES (3)");
        final DatabaseEngine restarted = assertKeptByTheLog();
        assertEquals("[3]", rows(restarted, "SELECT i FROM d.PUBLIC.s"));
        assertEquals("[1, INSERT] | [2, INSERT]", rows(restarted, "SELECT * FROM d.PUBLIC.t ORDER BY i"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRunInsideATransactionABlockAndAProcedureStaysApart(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK k WAREHOUSE = wh AS INSERT INTO t SELECT COUNT(*), 'task' FROM t",
            "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS $$ BEGIN INSERT INTO t VALUES (20, 'proc');"
            + " EXECUTE TASK k; INSERT INTO t VALUES (21, 'proc'); RETURN 1; END $$");
        run("BEGIN", "INSERT INTO t VALUES (10, 'rolled back')", "EXECUTE TASK k", "ROLLBACK");
        run("BEGIN", "INSERT INTO t VALUES (11, 'kept')", "EXECUTE TASK k", "COMMIT");
        assertKeptByTheLog();
        run("CALL p()", "EXECUTE IMMEDIATE $$ BEGIN EXECUTE TASK k; EXECUTE TASK k; END $$");
        if (parallel) {
            // There a procedure's statements are logged where they ran, the runs between them.
            assertKeptByTheLog();
        } else {
            assertTrue(checkpointed(), "a CALL logged as one owes a checkpoint for the run inside it");
            assertEquals(left(engine.getEngine()), left(afterACrash()));
        }
    }

    /**
     * An engine its application drives itself logs a block as one record, after the runs inside it, which read what
     * the block had committed: a checkpoint keeps the two in their order.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aBlockLoggedAsOneRunsNoTaskAgain(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK k WAREHOUSE = wh AS INSERT INTO t SELECT COUNT(*), 'task' FROM t");
        final DatabaseEngine direct = engine.getEngine();
        direct.execute("EXECUTE IMMEDIATE $$ BEGIN INSERT INTO d.PUBLIC.t VALUES (10, 'a'); EXECUTE TASK d.PUBLIC.k;"
            + " INSERT INTO d.PUBLIC.t VALUES (11, 'b'); EXECUTE TASK d.PUBLIC.k; END $$");
        assertEquals("[1, task] | [3, task] | [10, a] | [11, b]", rows(direct, "SELECT * FROM d.PUBLIC.t ORDER BY i"));
        assertTrue(checkpointed());
        assertEquals(left(direct), left(afterACrash()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anAlertsEvaluationsComeBack(final boolean parallel) throws Exception {
        start(parallel, "CREATE ALERT a WAREHOUSE = wh SCHEDULE = '60 MINUTE' IF (EXISTS (SELECT 1 FROM t WHERE i = 1))"
            + " THEN INSERT INTO t VALUES (2, 'alert')",
            "CREATE ALERT bad WAREHOUSE = wh SCHEDULE = '60 MINUTE' SUSPEND_ALERT_AFTER_NUM_FAILURES = 2"
            + " IF (EXISTS (SELECT 1)) THEN INSERT INTO nosuch VALUES (1)",
            "ALTER ALERT a RESUME", "ALTER ALERT bad RESUME");
        evaluate("A");
        run("INSERT INTO t VALUES (1, 'x')");
        evaluate("A");
        run("EXECUTE ALERT a");
        evaluate("BAD");
        assertKeptByTheLog();
        evaluate("BAD");
        final DatabaseEngine restarted = assertKeptByTheLog();
        assertEquals("SUSPENDED", String.valueOf(home(restarted).getAlert("BAD").getState()));
        assertEquals("STARTED", String.valueOf(home(restarted).getAlert("A").getState()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aBodyMayChangeItsTaskAndTheCatalog(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS BEGIN"
            + " CREATE OR REPLACE TABLE made AS SELECT 1 AS n; CREATE TEMPORARY TABLE mine (i INT);"
            + " INSERT INTO mine VALUES (7); INSERT INTO t SELECT i, 'temp' FROM mine;"
            + " BEGIN TRANSACTION; INSERT INTO t VALUES (8, 'committed'); COMMIT;"
            + " BEGIN TRANSACTION; INSERT INTO t VALUES (9, 'undone'); ROLLBACK;"
            + " ALTER TASK k SUSPEND; END", "ALTER TASK k RESUME");
        fire("K");
        final DatabaseEngine restarted = assertKeptByTheLog();
        assertEquals("[7, temp] | [8, committed]", rows(restarted, "SELECT * FROM d.PUBLIC.t ORDER BY i"));
        assertEquals("[1]", rows(restarted, "SELECT n FROM d.PUBLIC.made"));
        assertEquals("SUSPENDED", String.valueOf(home(restarted).getTask("K").getState()));
        run("CREATE OR REPLACE TASK k WAREHOUSE = wh AS BEGIN INSERT INTO t VALUES (12, 'self'); DROP TASK k;"
            + " INSERT INTO t SELECT 13, SYSTEM$CURRENT_USER_TASK_NAME(); END", "EXECUTE TASK k");
        assertKeptByTheLog();
    }

    /** The log is copied after every record of a graph's run: each prefix restarts to what had committed by then. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCrashAnywhereInAGraphsRunKeepsWhatHadCommitted(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK root WAREHOUSE = wh SCHEDULE = '60 MINUTE' AS BEGIN INSERT INTO t VALUES (1, 'a');"
            + " INSERT INTO t VALUES (2, 'b'); END",
            "CREATE TASK child WAREHOUSE = wh AFTER root AS INSERT INTO t VALUES (3, 'c')",
            "ALTER TASK child RESUME", "ALTER TASK root RESUME");
        final byte[] before = Files.readAllBytes(WriteAheadLog.fileOf(data.resolve("wal.log")));
        fire("ROOT");
        final byte[] after = Files.readAllBytes(WriteAheadLog.fileOf(data.resolve("wal.log")));
        final List<String> seen = new ArrayList<String>();
        for (int length = before.length; length <= after.length; length++) {
            // Every length would do; one in a few keeps the test short, and the last is the whole log.
            if (length != after.length && (length - before.length) % 397 != 0) {
                continue;
            }
            final Path crashed = dir.resolve("cut" + length);
            copy(data, crashed);
            Files.write(WriteAheadLog.fileOf(crashed.resolve("wal.log")), Arrays.copyOf(after, length));
            final ConcurrentDatabaseEngine restarted = open(crashed);
            assertEquals("[]", restarted.getEngine().getWalReplayFailures().toString());
            final Schema schema = home(restarted.getEngine());
            final String state = restarted.getEngine().executeQuery("SELECT * FROM d.PUBLIC.t").getRows().size() + " rows, "
                + schema.getTask("ROOT").getExecutionHistory().size() + " root, "
                + schema.getTask("CHILD").getExecutionHistory().size() + " child, " + schema.getTask("ROOT").getState();
            if (seen.isEmpty() || !seen.get(seen.size() - 1).equals(state)) {
                seen.add(state);
            }
            restarted.shutdown();
        }
        final List<String> possible = Arrays.asList("0 rows, 0 root, 0 child, STARTED",
            "1 rows, 0 root, 0 child, STARTED", "2 rows, 0 root, 0 child, STARTED",
            "2 rows, 1 root, 0 child, STARTED", "3 rows, 1 root, 0 child, STARTED",
            "3 rows, 1 root, 1 child, STARTED");
        assertEquals(possible, seen);
    }

    /** What the log cannot run again still owes a checkpoint: a handler's answers. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRunWhoseStatementCallsAHandlerStillWritesACheckpoint(final boolean parallel) throws Exception {
        start(parallel, "CREATE FUNCTION f(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS"
            + " $$ class H { public static int f(int x) { return x + 1; } } $$",
            "CREATE TASK reads WAREHOUSE = wh AS SELECT f(1)",
            "CREATE TASK writes WAREHOUSE = wh AS INSERT INTO t SELECT f(1), 'handled'");
        fire("READS");
        assertKeptByTheLog();
        fire("WRITES");
        assertTrue(checkpointed());
        final DatabaseEngine restarted = afterACrash();
        assertEquals(left(engine.getEngine()), left(restarted));
        assertNotEquals("", rows(restarted, "SELECT * FROM d.PUBLIC.t"));
    }

    /** A checkpoint keeps what a run left as the log did: what a task returned and the failures its graph counts. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCheckpointKeepsWhatRunsLeft(final boolean parallel) throws Exception {
        start(parallel, "CREATE TASK k WAREHOUSE = wh SCHEDULE = '60 MINUTE' SUSPEND_TASK_AFTER_NUM_FAILURES = 5 AS"
            + " BEGIN CALL SYSTEM$SET_RETURN_VALUE('v'); SELECT 1/0; END", "ALTER TASK k RESUME");
        fire("K");
        fire("K");
        engine.getEngine().checkpoint();
        final DatabaseEngine restarted = afterACrash();
        assertEquals(2, home(restarted).getTask("K").getFailureCount());
        assertEquals(left(engine.getEngine()), left(restarted));
    }
}
