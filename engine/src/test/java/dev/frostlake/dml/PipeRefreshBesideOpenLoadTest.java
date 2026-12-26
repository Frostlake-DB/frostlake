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

package dev.frostlake.dml;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DatabaseDriver;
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
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pipe's refresh beside a load another session's open transaction made of the same file into the same table: the
 * refresh waits for that transaction, as a COPY of a session does, and then passes the file over where the load
 * committed and loads it where the load was rolled back. The file's rows are in the table once either way.
 *
 * <p>Sessions of one engine, so the class is embedded-only. Each case runs with sessions' statements one at a time
 * and computed beside each other.
 */
public class PipeRefreshBesideOpenLoadTest {

    private static final String TASK_RUNS = "SELECT name, state, error_code, error_message FROM"
        + " TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE state <> 'SCHEDULED' ORDER BY name";

    private static final AtomicInteger ENGINES = new AtomicInteger();

    private ConcurrentDatabaseEngine concurrent;
    private SessionContext holder;
    private SessionContext other;
    private SessionContext third;
    private Path dir;

    private void start(final boolean parallelWrites) throws IOException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        start(properties);
    }

    private void start(final Properties properties) throws IOException {
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        holder = concurrent.createSession();
        other = concurrent.createSession();
        third = concurrent.createSession();
        say(other, "CREATE DATABASE prl_db");
        say(other, "USE SCHEMA prl_db.public");
        say(holder, "USE SCHEMA prl_db.public");
        say(third, "USE SCHEMA prl_db.public");
        say(other, "CREATE TABLE t (id INT, v INT)");
        dir = Files.createTempDirectory("pipe_refresh_load_");
        final Path file = dir.resolve("rows.csv");
        Files.writeString(file, "7,7\n8,8\n");
        say(other, "CREATE STAGE st");
        say(other, "PUT file://" + file.toAbsolutePath() + " @st AUTO_COMPRESS=FALSE");
        say(other, "CREATE PIPE p AS COPY INTO t FROM @st");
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

    /** A statement's rows as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal. */
    private String say(final SessionContext session, final String sql) {
        try {
            final ResultSet rows = concurrent.executeQuery(sql, session);
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    private static String masked(final String text) {
        return text.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<QID>")
            .replaceAll("\\b\\d{19}\\b", "<TXN>");
    }

    /** Sends a statement of a session on a thread of its own. */
    private Thread sending(final SessionContext session, final String sql, final AtomicReference<String> answer) {
        final Thread run = new Thread(new Runnable() {
            @Override
            public void run() {
                answer.set(say(session, sql));
            }
        }, "refreshing-session");
        run.start();
        return run;
    }

    /**
     * Whether a statement comes to wait for a lock: SHOW LOCKS lists a WAITING one. A statement that does not wait
     * ends, and the look ends with it.
     */
    private boolean comesToWait(final Thread run) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (System.nanoTime() < deadline) {
            final boolean ended = !run.isAlive();
            for (final String row : say(third, "SHOW LOCKS IN ACCOUNT").split(" ;; ")) {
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
        assertFalse(run.isAlive(), "the statement did not end");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshWaitsForTheTransactionThatLoadedItsFileAndPassesTheFileOver(final boolean parallelWrites)
            throws InterruptedException, IOException {
        start(parallelWrites);
        say(holder, "BEGIN");
        assertEquals("st/rows.csv|LOADED|2|2|1|0|null|null|null|null", say(holder, "COPY INTO t FROM @st"));
        final AtomicReference<String> answer = new AtomicReference<String>();
        final Thread refresh = sending(other, "ALTER PIPE p REFRESH", answer);
        assertTrue(comesToWait(refresh), "the refresh loaded a file an open transaction has loaded");
        // The holder's own statements run while the refresh waits, its COMMIT among them.
        assertEquals("7 ;; 8", say(holder, "SELECT id FROM t ORDER BY id"));
        assertEquals("", say(third, "SELECT id FROM t ORDER BY id"));
        say(holder, "COMMIT");
        join(refresh);
        assertEquals("Statement executed successfully.", answer.get());
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
        assertEquals("", say(third, "SHOW LOCKS IN ACCOUNT"));
        // The file counts as loaded for the pipe and for a session alike.
        say(other, "ALTER PIPE p REFRESH");
        assertEquals("Copy executed with 0 files processed.", say(third, "COPY INTO t FROM @st"));
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshLoadsTheFileOfALoadThatWasRolledBack(final boolean parallelWrites)
            throws InterruptedException, IOException {
        start(parallelWrites);
        say(holder, "BEGIN");
        say(holder, "COPY INTO t FROM @st");
        final AtomicReference<String> answer = new AtomicReference<String>();
        final Thread refresh = sending(other, "ALTER PIPE p REFRESH", answer);
        assertTrue(comesToWait(refresh), "the refresh loaded a file an open transaction has loaded");
        say(holder, "ROLLBACK");
        join(refresh);
        assertEquals("Statement executed successfully.", answer.get());
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
        assertEquals("", say(third, "SHOW LOCKS IN ACCOUNT"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshOfTheSessionThatLoadedTheFileEndsItsTransactionFirst(final boolean parallelWrites)
            throws IOException {
        start(parallelWrites);
        say(holder, "BEGIN");
        say(holder, "COPY INTO t FROM @st");
        // ALTER PIPE commits the open transaction as any DDL does: the load is done by the time the pipe looks.
        assertEquals("Statement executed successfully.", say(holder, "ALTER PIPE p REFRESH"));
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
        say(holder, "COMMIT");
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshATaskRunsWaitsAsTheTasksOwnLoadDoes(final boolean parallelWrites)
            throws InterruptedException, IOException {
        start(parallelWrites);
        say(other, "CREATE TASK tk AS ALTER PIPE p REFRESH");
        say(holder, "BEGIN");
        say(holder, "COPY INTO t FROM @st");
        final AtomicReference<String> answer = new AtomicReference<String>();
        final Thread run = sending(other, "EXECUTE TASK tk", answer);
        assertTrue(comesToWait(run), "the refresh loaded a file an open transaction has loaded");
        say(holder, "COMMIT");
        join(run);
        assertEquals("Task TK is scheduled to run immediately.", answer.get());
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
        assertEquals("TK|SUCCEEDED|null|null", say(third, TASK_RUNS));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshATaskRunsInsideTheTransactionThatLoadedTheFileIsRefusedAsTheTasksOwnLoadIs(
            final boolean parallelWrites) throws IOException {
        start(parallelWrites);
        say(other, "CREATE TASK tc AS COPY INTO t FROM @st");
        say(other, "CREATE TASK tk AS ALTER PIPE p REFRESH");
        say(holder, "BEGIN");
        say(holder, "COPY INTO t FROM @st");
        // The run's session is not the one that started it: it would wait for the transaction that waits for it.
        final String refused = "|FAILED|000628|Statement '<QID>' has locked table 'T' in transaction <TXN> and this"
            + " lock has not yet been released.\nYour statement '<QID>' was aborted because a deadlock with this lock"
            + " was detected.";
        assertEquals("Task TC is scheduled to run immediately.", say(holder, "EXECUTE TASK tc"));
        assertEquals("TC" + refused, masked(say(third, TASK_RUNS)));
        assertEquals("Task TK is scheduled to run immediately.", say(holder, "EXECUTE TASK tk"));
        assertEquals("TC" + refused + " ;; TK" + refused, masked(say(third, TASK_RUNS)));
        assertEquals("", say(third, "SELECT id FROM t ORDER BY id"));
        say(holder, "COMMIT");
        assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshWaitsForAnInProcessConnectionsLoad(final boolean parallelWrites)
            throws InterruptedException, IOException, SQLException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final String name = "pipe_refresh_open_load_" + ENGINES.incrementAndGet();
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        DatabaseDriver.registerDirectEngine(name, engine);
        dir = Files.createTempDirectory("pipe_refresh_load_");
        final Path file = dir.resolve("rows.csv");
        Files.writeString(file, "7,7\n8,8\n");
        try (Connection holding = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection refreshing = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection looking = DriverManager.getConnection("jdbc:frostlake:direct:" + name)) {
            tell(looking, "CREATE DATABASE prl_db");
            tell(looking, "USE SCHEMA prl_db.public");
            tell(holding, "USE SCHEMA prl_db.public");
            tell(refreshing, "USE SCHEMA prl_db.public");
            tell(looking, "CREATE TABLE t (id INT, v INT)");
            tell(looking, "CREATE STAGE st");
            tell(looking, "PUT file://" + file.toAbsolutePath() + " @st AUTO_COMPRESS=FALSE");
            tell(looking, "CREATE PIPE p AS COPY INTO t FROM @st");
            tell(holding, "BEGIN");
            tell(holding, "COPY INTO t FROM @st");
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            final Thread refresh = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        tell(refreshing, "ALTER PIPE p REFRESH");
                    } catch (final SQLException | RuntimeException failed) {
                        failure.set(failed);
                    }
                }
            }, "refreshing-connection");
            refresh.start();
            boolean waits = false;
            final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            while (!waits && refresh.isAlive() && System.nanoTime() < deadline) {
                waits = tell(looking, "SHOW LOCKS IN ACCOUNT").contains("|WAITING|");
                Thread.yield();
            }
            assertTrue(waits, "the refresh loaded a file an open transaction has loaded");
            tell(holding, "COMMIT");
            join(refresh);
            assertNull(failure.get());
            assertEquals("7|8|", tell(looking, "SELECT id FROM t ORDER BY id"));
        } finally {
            DatabaseDriver.unregisterDirectEngine(name);
            engine.shutdown();
        }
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
    public void whatARefreshLeftAfterItsWaitIsThereAfterARestart(final boolean parallelWrites)
            throws InterruptedException, IOException {
        final Path state = Files.createTempDirectory("pipe_refresh_wal_");
        try {
            Files.createDirectories(state.resolve("stages"));
            final Properties properties = new Properties();
            properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            properties.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, state.resolve("wal.log").toString());
            start(properties);
            say(other, "CREATE TABLE u (id INT, v INT)");
            say(other, "CREATE PIPE q AS COPY INTO u FROM @st");
            say(holder, "BEGIN");
            say(holder, "COPY INTO t FROM @st");
            final AtomicReference<String> answer = new AtomicReference<String>();
            final Thread refresh = sending(other, "ALTER PIPE p REFRESH", answer);
            assertTrue(comesToWait(refresh), "the refresh loaded a file an open transaction has loaded");
            say(holder, "COMMIT");
            join(refresh);
            // The other table: its load is rolled back, and the refresh that waited for it loads the file.
            say(holder, "BEGIN");
            say(holder, "COPY INTO u FROM @st");
            final Thread second = sending(other, "ALTER PIPE q REFRESH", answer);
            assertTrue(comesToWait(second), "the refresh loaded a file an open transaction has loaded");
            say(holder, "ROLLBACK");
            join(second);
            assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
            assertEquals("7 ;; 8", say(third, "SELECT id FROM u ORDER BY id"));
            concurrent.shutdown();
            // The engine starts again over what it logged.
            concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
            third = concurrent.createSession();
            say(third, "USE SCHEMA prl_db.public");
            assertEquals("7 ;; 8", say(third, "SELECT id FROM t ORDER BY id"));
            assertEquals("7 ;; 8", say(third, "SELECT id FROM u ORDER BY id"));
            assertEquals("Copy executed with 0 files processed.", say(third, "COPY INTO t FROM @st"));
            assertEquals("Copy executed with 0 files processed.", say(third, "COPY INTO u FROM @st"));
        } finally {
            if (concurrent != null) {
                concurrent.shutdown();
                concurrent = null;
            }
            delete(state.toFile());
        }
    }
}
