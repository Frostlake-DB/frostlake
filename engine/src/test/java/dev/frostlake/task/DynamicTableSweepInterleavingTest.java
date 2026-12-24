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
import dev.frostlake.EngineQueueWait;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DatabaseDriver;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A statement that comes to wait for the engine while the dynamic tables' sweep refreshes one of two due tables is
 * served before the sweep refreshes the other: the sweep holds the engine for one table at a time and stands behind
 * the statements that waited meanwhile. The statement is started once the first table has refreshed, the sweep
 * still holding the engine, and the sweep goes on once the statement is queued for the engine; what the statement
 * reads or writes then tells that it ran after the first refresh and before the second. Where the sweep shares the
 * engine - sessions' statements computed beside each other, on an engine that keeps no log - a query and an INSERT
 * wait for nothing: they have run, between the two refreshes, before the sweep goes on.
 *
 * <p>Engine internals - the sweep runs on a thread of the test's own, and the engine's lock is looked at - so the
 * class is embedded-only. Each case runs with sessions' statements one at a time and computed beside each other.
 */
public class DynamicTableSweepInterleavingTest {

    private static final String SCHEDULED = "SELECT name FROM TABLE(INFORMATION_SCHEMA.DYNAMIC_TABLE_REFRESH_HISTORY())"
        + " WHERE refresh_trigger = 'SCHEDULED' ORDER BY refresh_start_time";

    private static final AtomicInteger ENGINES = new AtomicInteger();

    private ConcurrentDatabaseEngine concurrent;
    private SessionContext setup;
    private SessionContext waiting;

    private void start(final boolean parallelWrites) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        setup = concurrent.createSession();
        waiting = concurrent.createSession();
        say(setup, "CREATE DATABASE swi_db");
        say(setup, "USE SCHEMA swi_db.public");
        say(waiting, "USE SCHEMA swi_db.public");
        for (final String statement : objects()) {
            say(setup, statement);
        }
    }

    /** Two tables and a dynamic table over each, due an hour after it was made. */
    private static List<String> objects() {
        return Arrays.asList(
            "CREATE WAREHOUSE swi_wh",
            "CREATE TABLE first_src (k INT)",
            "CREATE TABLE second_src (k INT)",
            "INSERT INTO first_src VALUES (1)",
            "INSERT INTO second_src VALUES (1)",
            "CREATE DYNAMIC TABLE first_dt TARGET_LAG = '1 hour' WAREHOUSE = swi_wh AS SELECT k FROM first_src",
            "CREATE DYNAMIC TABLE second_dt TARGET_LAG = '1 hour' WAREHOUSE = swi_wh AS SELECT k FROM second_src",
            "INSERT INTO first_src VALUES (2)",
            "INSERT INTO second_src VALUES (2)");
    }

    @AfterEach
    public void tearDown() {
        if (concurrent != null) {
            concurrent.shutdown();
        }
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

    private static Thread thread(final String name, final Runnable work, final AtomicReference<Throwable> failure) {
        return new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    work.run();
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
    }

    private static void join(final Thread thread) throws InterruptedException {
        thread.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(thread.isAlive(), "the thread \"" + thread.getName() + "\" did not end");
    }

    /**
     * Sweeps the two due tables on a thread of its own, as the scheduler's timer does. The statement starts when
     * the first table has refreshed, and the sweep goes on holding the engine until the statement waits for it.
     *
     * @return the tables the sweep refreshed, in its order
     */
    private static List<String> sweepWith(final DatabaseEngine engine, final Thread statement,
                                          final AtomicReference<Throwable> failure) throws InterruptedException {
        final List<String> refreshed = Collections.synchronizedList(new ArrayList<String>());
        engine.getTaskScheduler().listenToSweeps(new DynamicTableSweepListener() {
            @Override
            public void refreshed(final String database, final String schema, final String table) {
                refreshed.add(table);
                if (refreshed.size() == 1) {
                    statement.start();
                    if (EngineQueueWait.refreshesShare(engine)) {
                        // The sweep shares the engine: a statement that changes nothing of the catalog waits for
                        // nothing and has ended before the sweep goes on; one that does waits as before.
                        EngineQueueWait.untilQueuedOrEnded(engine, statement);
                    } else {
                        EngineQueueWait.untilQueued(engine, statement);
                    }
                }
            }
        });
        final Thread sweep = thread("dynamic-table-sweep", new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().sweepDynamicTables(Instant.now().plus(Duration.ofHours(2)));
            }
        }, failure);
        sweep.start();
        join(sweep);
        join(statement);
        assertNull(failure.get());
        return refreshed;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aQueryThatWaitedReadsBetweenTheTwoRefreshes(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final AtomicReference<String> read = new AtomicReference<String>();
        final Thread query = thread("waiting-query", new Runnable() {
            @Override
            public void run() {
                read.set(say(waiting, SCHEDULED));
            }
        }, failure);
        assertEquals(Arrays.asList("FIRST_DT", "SECOND_DT"), sweepWith(concurrent.getEngine(), query, failure));
        assertEquals("FIRST_DT", read.get(), "the query ran after the first table's refresh and before the second's");
        assertEquals("FIRST_DT ;; SECOND_DT", say(setup, SCHEDULED));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anInsertThatWaitedIsReadByTheSecondRefresh(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final AtomicReference<String> answered = new AtomicReference<String>();
        final Thread insert = thread("waiting-insert", new Runnable() {
            @Override
            public void run() {
                answered.set(say(waiting, "INSERT INTO second_src VALUES (3)"));
            }
        }, failure);
        assertEquals(Arrays.asList("FIRST_DT", "SECOND_DT"), sweepWith(concurrent.getEngine(), insert, failure));
        assertEquals("1", answered.get());
        // The row was written while the sweep held nothing: the second table's refresh, which came after, read it.
        assertEquals("1 ;; 2 ;; 3", say(setup, "SELECT k FROM second_dt ORDER BY 1"));
        assertEquals("1 ;; 2", say(setup, "SELECT k FROM first_dt ORDER BY 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSuspendThatWaitedKeepsTheSecondTableFromRefreshing(final boolean parallelWrites)
            throws InterruptedException {
        start(parallelWrites);
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final AtomicReference<String> answered = new AtomicReference<String>();
        final Thread suspend = thread("waiting-suspend", new Runnable() {
            @Override
            public void run() {
                answered.set(say(waiting, "ALTER DYNAMIC TABLE second_dt SUSPEND"));
            }
        }, failure);
        // The statement takes the engine alone, as the sweep does, and has it before the sweep's second hold.
        assertEquals(Arrays.asList("FIRST_DT"), sweepWith(concurrent.getEngine(), suspend, failure));
        assertFalse(answered.get().startsWith("REFUSED"), answered.get());
        assertEquals("FIRST_DT", say(setup, SCHEDULED));
        assertEquals("1", say(setup, "SELECT k FROM second_dt ORDER BY 1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void anInProcessConnectionsQueryReadsBetweenTheTwoRefreshes(final boolean parallelWrites)
            throws InterruptedException, SQLException {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        final String name = "dynamic_table_sweep_interleaving_" + ENGINES.incrementAndGet();
        final DatabaseEngine engine = new DatabaseEngine(new EngineConfig(properties));
        DatabaseDriver.registerDirectEngine(name, engine);
        try (Connection making = DriverManager.getConnection("jdbc:frostlake:direct:" + name);
             Connection reading = DriverManager.getConnection("jdbc:frostlake:direct:" + name)) {
            tell(making, "CREATE DATABASE swi_db");
            tell(making, "USE SCHEMA swi_db.public");
            tell(reading, "USE SCHEMA swi_db.public");
            for (final String statement : objects()) {
                tell(making, statement);
            }
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            final AtomicReference<String> read = new AtomicReference<String>();
            final Thread query = thread("waiting-connection", new Runnable() {
                @Override
                public void run() {
                    try {
                        read.set(tell(reading, SCHEDULED));
                    } catch (final SQLException refused) {
                        throw new IllegalStateException(refused);
                    }
                }
            }, failure);
            assertEquals(Arrays.asList("FIRST_DT", "SECOND_DT"), sweepWith(engine, query, failure));
            assertEquals("FIRST_DT|", read.get());
            assertEquals("FIRST_DT|SECOND_DT|", tell(making, SCHEDULED));
        } finally {
            DatabaseDriver.unregisterDirectEngine(name);
            engine.shutdown();
        }
    }

    /** A statement's cells over a connection, each followed by a bar; nothing for a statement without rows. */
    private static String tell(final Connection connection, final String sql) throws SQLException {
        final StringBuilder out = new StringBuilder();
        try (Statement statement = connection.createStatement()) {
            if (statement.execute(sql)) {
                try (java.sql.ResultSet rows = statement.getResultSet()) {
                    while (rows.next()) {
                        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                            out.append(rows.getString(i)).append('|');
                        }
                    }
                }
            }
        }
        return out.toString();
    }
}
