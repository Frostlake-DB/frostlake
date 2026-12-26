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
import dev.frostlake.jdbc.DatabaseDriver;
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run the scheduler starts on a thread of its own regards the locks open transactions hold, as a session's
 * statement does: a task's statement that would change a row of a table another session's transaction has written
 * waits for that transaction, the engine given up meanwhile so that the holder can end, and then runs over what the
 * holder left. Neither change is lost. A run whose task sets a LOCK_TIMEOUT the wait passes fails with the lock
 * refusal, and so does one that may not wait at all.
 *
 * <p>Engine internals - the scheduler's timer is fired on a thread of the test's own - so the class is
 * embedded-only. Each case runs with sessions' statements one at a time and computed beside each other.
 */
public class ScheduledRunTableLockTest {

    private static final String LOCKED = "Statement '<QID>' has locked table 'T' in transaction <TXN> and this lock"
        + " has not yet been released.\nYour statement '<QID>' was aborted because waiting for this lock is ";

    private static final AtomicInteger ENGINES = new AtomicInteger();

    private ConcurrentDatabaseEngine concurrent;
    private SessionContext holder;
    private SessionContext other;
    private Path dir;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        start(properties);
    }

    private void start(final Properties properties) {
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        holder = concurrent.createSession();
        other = concurrent.createSession();
        say(other, "CREATE DATABASE srt_db");
        say(other, "USE SCHEMA srt_db.public");
        say(holder, "USE SCHEMA srt_db.public");
        say(other, "CREATE TABLE t (id INT, v INT, w INT)");
        say(other, "INSERT INTO t VALUES (1, 1, 0), (2, 2, 0)");
    }

    @AfterEach
    public void tearDown() {
        if (concurrent != null) {
            concurrent.shutdown();
        }
        if (dir != null) {
            delete(dir.toFile());
        }
    }

    private static void delete(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                delete(child);
            }
        }
        file.delete();
    }

    /** A statement's rows as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal, the IDs masked. */
    private String say(final SessionContext session, final String sql) {
        String answer;
        try {
            final ResultSet rows = concurrent.executeQuery(sql, session);
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            answer = out.toString();
        } catch (final RuntimeException refused) {
            answer = "REFUSED " + refused.getMessage();
        }
        return masked(answer);
    }

    private static String masked(final String text) {
        return text == null ? null
            : text.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<QID>")
                .replaceAll("\\b\\d{19}\\b", "<TXN>");
    }

    /** Fires a task's timer on a thread of its own, as the scheduler does. */
    private Thread fire(final String name, final AtomicReference<Throwable> failure) {
        final DatabaseEngine engine = concurrent.getEngine();
        final Task task = engine.getCatalog().getDatabase("SRT_DB").getSchema("PUBLIC").getTask(name);
        final String key = TaskScheduler.schedulerKey("SRT_DB", "PUBLIC", name);
        return onSchedulerThread(new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().fireScheduled(key, task);
            }
        }, failure);
    }

    /** Runs what a timer of the scheduler runs on a thread of its own. */
    private static Thread onSchedulerThread(final Runnable fired, final AtomicReference<Throwable> failure) {
        final Thread run = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    fired.run();
                } catch (final Throwable failed) {
                    failure.set(failed);
                }
            }
        }, "scheduled-run");
        run.start();
        return run;
    }

    /**
     * Whether a run comes to wait for a lock: SHOW LOCKS lists a WAITING one. A run that does not wait ends, and
     * the look ends with it.
     */
    private boolean comesToWait(final Thread run) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (System.nanoTime() < deadline) {
            final boolean ended = !run.isAlive();
            for (final String row : say(other, "SHOW LOCKS IN ACCOUNT").split(" ;; ")) {
                if (row.contains("|WAITING|")) {
                    return true;
                }
            }
            if (ended) {
                return false;
            }
            Thread.yield();
        }
        return false;
    }

    private static void join(final Thread run) throws InterruptedException {
        run.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(run.isAlive(), "the run did not end");
    }

    private String lastRun(final String task) {
        return say(other, "SELECT state, error_code, error_message FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY())"
            + " WHERE name = '" + task + "' AND state <> 'SCHEDULED' ORDER BY scheduled_time DESC LIMIT 1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledTaskWaitsForTheTransactionHoldingItsTable(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' AS UPDATE t SET v = v + 10, w = 5 WHERE id = 1");
        say(other, "ALTER TASK bump RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("BUMP", failure);
        assertTrue(comesToWait(run), "the run wrote a table an open transaction holds");
        assertEquals("EXECUTING|null|null", lastRun("BUMP"));
        // The holder's own statements run while the run waits, its COMMIT among them, and so do other sessions'.
        assertEquals("1|2|0", say(holder, "SELECT id, v, w FROM t WHERE id = 1"));
        assertEquals("1|1|0", say(other, "SELECT id, v, w FROM t WHERE id = 1"));
        say(holder, "COMMIT");
        join(run);
        assertNull(failure.get());
        assertEquals("1|12|5 ;; 2|2|0", say(other, "SELECT id, v, w FROM t ORDER BY id"));
        assertEquals("SUCCEEDED|null|null", lastRun("BUMP"));
        assertEquals("", say(other, "SHOW LOCKS IN ACCOUNT"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledTaskRunsOverWhatARollbackLeft(final boolean parallelWrites) throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' AS DELETE FROM t WHERE v = 2");
        say(other, "ALTER TASK bump RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = 2 WHERE id = 1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("BUMP", failure);
        assertTrue(comesToWait(run), "the run wrote a table an open transaction holds");
        say(holder, "ROLLBACK");
        join(run);
        assertNull(failure.get());
        assertEquals("1|1|0", say(other, "SELECT id, v, w FROM t ORDER BY id"));
        assertEquals("SUCCEEDED|null|null", lastRun("BUMP"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledTaskThatMayNotWaitIsRefused(final boolean parallelWrites) throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' LOCK_TIMEOUT = 0 AS UPDATE t SET v = v + 10 WHERE id = 1");
        say(other, "ALTER TASK bump RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("BUMP", failure);
        join(run);
        assertNull(failure.get());
        assertEquals("FAILED|000626|" + LOCKED + "currently not allowed.", lastRun("BUMP"));
        say(holder, "COMMIT");
        assertEquals("1|2|0 ;; 2|2|0", say(other, "SELECT id, v, w FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledTaskGivesUpAtItsLockTimeout(final boolean parallelWrites) throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' LOCK_TIMEOUT = 1 AS UPDATE t SET v = v + 10 WHERE id = 1");
        say(other, "ALTER TASK bump RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("BUMP", failure);
        join(run);
        assertNull(failure.get());
        assertEquals("FAILED|000627|" + LOCKED + "limited to 1 seconds.", lastRun("BUMP"));
        // The engine is the run's again once it gave up: a session's statement runs after it as before.
        say(holder, "COMMIT");
        assertEquals("1|2|0 ;; 2|2|0", say(other, "SELECT id, v, w FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledTaskWaitsForTheTransactionHoldingItsStream(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE TABLE sink (id INT)");
        say(other, "CREATE STREAM s ON TABLE t");
        say(other, "INSERT INTO t VALUES (3, 3, 0)");
        say(other, "CREATE TASK drain SCHEDULE = '60 MINUTE' AS INSERT INTO sink SELECT id FROM s");
        say(other, "ALTER TASK drain RESUME");
        say(holder, "BEGIN");
        say(holder, "INSERT INTO sink SELECT id FROM s");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("DRAIN", failure);
        assertTrue(comesToWait(run), "the run read a stream an open transaction holds");
        say(holder, "COMMIT");
        join(run);
        assertNull(failure.get());
        // The holder consumed the stream's row; the run read what was left of it, nothing.
        assertEquals("3", say(other, "SELECT id FROM sink ORDER BY id"));
        assertEquals("SUCCEEDED|null|null", lastRun("DRAIN"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledAlertsActionWaitsForTheTransactionHoldingItsTable(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        say(other, """
            CREATE ALERT al WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE'
            IF (EXISTS (SELECT 1 FROM t WHERE id = 1)) THEN UPDATE t SET w = w + 7 WHERE id = 1""");
        say(other, "ALTER ALERT al RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        final DatabaseEngine engine = concurrent.getEngine();
        final Alert alert = engine.getCatalog().getDatabase("SRT_DB").getSchema("PUBLIC").getAlertExact("AL");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = onSchedulerThread(new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().evaluateScheduled(TaskScheduler.alertKey("SRT_DB", "PUBLIC", "AL"),
                    "SRT_DB", "PUBLIC", alert);
            }
        }, failure);
        assertTrue(comesToWait(run), "the alert's action wrote a table an open transaction holds");
        say(holder, "COMMIT");
        join(run);
        assertNull(failure.get());
        assertEquals("1|2|7", say(other, "SELECT id, v, w FROM t WHERE id = 1"));
        assertEquals("TRIGGERED|null", say(other, "SELECT state, sql_error_message FROM "
            + "TABLE(INFORMATION_SCHEMA.ALERT_HISTORY()) WHERE name = 'AL' AND state <> 'SCHEDULED'"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aLoadOfAScheduledTaskWaitsForTheTransactionThatLoadedItsFile(final boolean parallelWrites)
            throws InterruptedException, IOException {
        start(parallelWrites);
        dir = Files.createTempDirectory("scheduled_run_lock_");
        final Path file = dir.resolve("rows.csv");
        Files.writeString(file, "7,7,0\n8,8,0\n");
        say(other, "CREATE STAGE st");
        say(other, "PUT file://" + file.toAbsolutePath() + " @st AUTO_COMPRESS=FALSE");
        say(other, "CREATE TASK load SCHEDULE = '60 MINUTE' AS COPY INTO t FROM @st");
        say(other, "ALTER TASK load RESUME");
        say(holder, "BEGIN");
        say(holder, "COPY INTO t FROM @st");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("LOAD", failure);
        assertTrue(comesToWait(run), "the run loaded a file an open transaction has loaded");
        say(holder, "COMMIT");
        join(run);
        assertNull(failure.get());
        // The file was loaded by the transaction that committed: the run passes it over.
        assertEquals("1 ;; 2 ;; 7 ;; 8", say(other, "SELECT id FROM t ORDER BY id"));
        assertEquals("SUCCEEDED|null|null", lastRun("LOAD"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledRefreshReadsBesideAnOpenTransaction(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE DYNAMIC TABLE dt TARGET_LAG = '1 minute' WAREHOUSE = COMPUTE_WH AS SELECT id, v FROM t");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        final DatabaseEngine engine = concurrent.getEngine();
        final Instant later = Instant.now().plus(Duration.ofMinutes(2));
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = onSchedulerThread(new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().sweepDynamicTables(later);
            }
        }, failure);
        // A refresh changes no row of a table a session could hold: it reads what is committed and waits for nobody.
        join(run);
        assertNull(failure.get());
        assertEquals("1|1 ;; 2|2", say(other, "SELECT id, v FROM dt ORDER BY id"));
        assertEquals("1", say(other, "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY("
            + "NAME => 'SRT_DB.PUBLIC.DT')) WHERE refresh_trigger = 'SCHEDULED'"));
        say(holder, "COMMIT");
        assertEquals("1|2|0", say(other, "SELECT id, v, w FROM t WHERE id = 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aWaitingScheduledRunEndsWhenTheEngineShutsDown(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' AS UPDATE t SET v = v + 10 WHERE id = 1");
        say(other, "ALTER TASK bump RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread run = fire("BUMP", failure);
        assertTrue(comesToWait(run), "the run wrote a table an open transaction holds");
        concurrent.shutdown();
        concurrent = null;
        join(run);
        assertNull(failure.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aScheduledTaskWaitsForAnInProcessConnectionsTransaction(final boolean parallelWrites)
            throws InterruptedException, SQLException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final String name = "scheduled_run_table_lock_" + ENGINES.incrementAndGet();
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        DatabaseDriver.registerDirectEngine(name, engine);
        try (Connection holding = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection looking = DriverManager.getConnection("jdbc:frostlake:direct:" + name)) {
            tell(looking, "CREATE DATABASE srt_db");
            tell(looking, "USE SCHEMA srt_db.public");
            tell(holding, "USE SCHEMA srt_db.public");
            tell(looking, "CREATE TABLE t (id INT, v INT, w INT)");
            tell(looking, "INSERT INTO t VALUES (1, 1, 0)");
            tell(looking, "CREATE TASK bump SCHEDULE = '60 MINUTE' AS UPDATE t SET v = v + 10, w = 5 WHERE id = 1");
            tell(looking, "ALTER TASK bump RESUME");
            tell(holding, "BEGIN");
            tell(holding, "UPDATE t SET v = v + 1 WHERE id = 1");
            final Task task = engine.getCatalog().getDatabase("SRT_DB").getSchema("PUBLIC").getTask("BUMP");
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            final Thread run = onSchedulerThread(new Runnable() {
                @Override
                public void run() {
                    engine.getTaskScheduler().fireScheduled(TaskScheduler.schedulerKey("SRT_DB", "PUBLIC", "BUMP"),
                        task);
                }
            }, failure);
            assertTrue(comesToWait(run, looking), "the run wrote a table an open transaction holds");
            tell(holding, "COMMIT");
            join(run);
            assertNull(failure.get());
            assertEquals("1|12|5|", tell(looking, "SELECT id, v, w FROM t"));
        } finally {
            DatabaseDriver.unregisterDirectEngine(name);
            engine.shutdown();
        }
    }

    /** {@link #comesToWait(Thread)} as a connection sees it. */
    private static boolean comesToWait(final Thread run, final Connection looking) throws SQLException {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (System.nanoTime() < deadline) {
            final boolean ended = !run.isAlive();
            if (tell(looking, "SHOW LOCKS IN ACCOUNT").contains("|WAITING|")) {
                return true;
            }
            if (ended) {
                return false;
            }
            Thread.yield();
        }
        return false;
    }

    /** A statement's rows over a connection, each cell followed by a bar. */
    private static String tell(final Connection connection, final String sql) throws SQLException {
        final StringBuilder out = new StringBuilder();
        try (Statement statement = connection.createStatement()) {
            if (statement.execute(sql)) {
                final java.sql.ResultSet rows = statement.getResultSet();
                final int columns = rows.getMetaData().getColumnCount();
                while (rows.next()) {
                    for (int i = 1; i <= columns; i++) {
                        out.append(rows.getString(i)).append('|');
                    }
                }
            }
        }
        return out.toString();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void whatAScheduledTaskWroteAfterItsWaitIsThereAfterARestart(final boolean parallelWrites)
            throws InterruptedException, IOException {
        dir = Files.createTempDirectory("scheduled_run_lock_");
        Files.createDirectories(dir.resolve("stages"));
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        // Every commit takes a checkpoint, the engine's monitor with it: the holder's too, while the run waits.
        properties.setProperty(EngineConfig.PROP_DURABILITY_CHECKPOINT_INTERVAL, "1");
        start(properties);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' AS UPDATE t SET v = v + 10, w = 5 WHERE id = 1");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v * 3 WHERE id = 1");
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final DatabaseEngine engine = concurrent.getEngine();
        final Task task = engine.getCatalog().getDatabase("SRT_DB").getSchema("PUBLIC").getTask("BUMP");
        final Thread run = onSchedulerThread(new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().executeTaskNow(TaskScheduler.schedulerKey("SRT_DB", "PUBLIC", "BUMP"),
                    task);
            }
        }, failure);
        assertTrue(comesToWait(run), "the run wrote a table an open transaction holds");
        say(holder, "COMMIT");
        join(run);
        assertNull(failure.get());
        assertEquals("1|13|5", say(other, "SELECT id, v, w FROM t WHERE id = 1"));
        concurrent.shutdown();
        // The engine starts again over what it logged.
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        other = concurrent.createSession();
        assertEquals("1|13|5", say(other, "SELECT id, v, w FROM srt_db.public.t WHERE id = 1"));
    }
}
