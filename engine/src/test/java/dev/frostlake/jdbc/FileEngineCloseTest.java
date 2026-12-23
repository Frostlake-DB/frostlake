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

package dev.frostlake.jdbc;

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Closing the engine behind a {@code jdbc:frostlake:file:} directory and connecting to that directory exclude each
 * other: a connection asked for while the engine closes waits for the close and opens the directory anew, and one
 * asked for while another opens the directory shares that engine. A statement a connection of the closed engine
 * sends, one that waited for the engine while it closed included, is refused and changes nothing. The close is held
 * in the middle by holding the log it closes.
 */
public class FileEngineCloseTest {

    @TempDir
    Path dir;

    private Path data;
    private String url;

    @BeforeEach
    public void setUp() throws Exception {
        Class.forName("dev.frostlake.jdbc.DatabaseDriver");
        data = dir.resolve("data");
        Files.createDirectories(data.resolve("stages"));
        url = "jdbc:frostlake:file:" + data;
    }

    @AfterEach
    public void tearDown() throws Exception {
        DatabaseDriver.closeFileEngine(data.toString());
    }

    /** The log an engine closes as it shuts down. */
    private static Object logOf(final DatabaseEngine engine) throws Exception {
        final Field walField = DatabaseEngine.class.getDeclaredField("wal");
        walField.setAccessible(true);
        return walField.get(engine);
    }

    private static List<String> query(final Connection connection, final String sql) throws SQLException {
        final List<String> values = new ArrayList<String>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getString(1));
            }
        }
        return values;
    }

    /** Opens the directory, stores one row and answers the connection. */
    private Connection opened() throws SQLException {
        final Connection connection = DriverManager.getConnection(url);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE d");
            statement.execute("CREATE TABLE d.PUBLIC.t (i INT)");
            statement.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
        }
        return connection;
    }

    /** Starts the close of the directory's engine on a thread of its own. */
    private Thread closing(final AtomicReference<Object> outcome) {
        final Thread closer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    outcome.set(DatabaseDriver.closeFileEngine(data.toString()));
                } catch (final Throwable failed) {
                    outcome.set(failed);
                }
            }
        }, "closer");
        closer.start();
        return closer;
    }

    @Test
    public void aConnectionAskedForWhileTheEngineClosesOpensTheDirectoryAnew() throws Exception {
        final Connection first = opened();
        final DatabaseEngine engine = first.unwrap(DatabaseEngine.class);
        final AtomicReference<Object> closed = new AtomicReference<Object>();
        final AtomicReference<Object> connected = new AtomicReference<Object>();
        final Thread closer;
        final Thread connector = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    connected.set(DriverManager.getConnection(url));
                } catch (final Throwable failed) {
                    connected.set(failed);
                }
            }
        }, "connector");
        synchronized (logOf(engine)) {
            closer = closing(closed);
            BlockedThread.await(closer, DatabaseEngine.class, "shutDownAlone", null);
            connector.start();
            // It waits for the close: it neither fails over a directory still held nor is handed the closing engine.
            while (!BlockedThread.standsStillIn(connector, DatabaseDriver.class, "connectFile")) {
                if (!connector.isAlive()) {
                    fail("The connection did not wait for the close: " + connected.get());
                }
                Thread.onSpinWait();
            }
        }
        BoundedWait.join(closer);
        BoundedWait.join(connector);
        assertSame(engine, closed.get(), "the close answers the engine it closed");
        if (connected.get() instanceof Throwable) {
            throw new AssertionError("the connection failed", (Throwable) connected.get());
        }
        try (Connection second = (Connection) connected.get()) {
            assertNotSame(engine, second.unwrap(DatabaseEngine.class), "the directory is opened anew");
            assertEquals(Arrays.asList("1"), query(second, "SELECT i FROM d.PUBLIC.t"));
            try (Statement statement = second.createStatement()) {
                statement.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
            }
            assertEquals(Arrays.asList("1", "2"), query(second, "SELECT i FROM d.PUBLIC.t ORDER BY i"));
        }
    }

    @Test
    public void aStatementThatWaitedWhileTheEngineClosedIsRefused() throws Exception {
        final Connection first = opened();
        final Connection second = DriverManager.getConnection(url);
        final DatabaseEngine engine = first.unwrap(DatabaseEngine.class);
        final AtomicReference<Object> closed = new AtomicReference<Object>();
        final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
        final Thread closer;
        final Thread waiting = new Thread(new Runnable() {
            @Override
            public void run() {
                try (Statement statement = second.createStatement()) {
                    statement.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
                } catch (final Throwable refused) {
                    met.set(refused);
                }
            }
        }, "waiting");
        synchronized (logOf(engine)) {
            closer = closing(closed);
            BlockedThread.await(closer, DatabaseEngine.class, "shutDownAlone", null);
            waiting.start();
            BlockedThread.await(waiting, DirectConnection.class, "executeScoped", null);
        }
        BoundedWait.join(closer);
        BoundedWait.join(waiting);
        assertSame(engine, closed.get());
        assertNotNull(met.get(), "the statement is refused");
        assertEquals(SQLException.class, met.get().getClass());
        assertEquals("The engine has shut down: the statement was not run", met.get().getMessage());
        // A connection of the closed engine stays refused, and closes as any does.
        final SQLException later = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                query(first, "SELECT i FROM d.PUBLIC.t");
            }
        });
        assertEquals("The engine has shut down: the statement was not run", later.getMessage());
        first.close();
        second.close();
        try (Connection reopened = DriverManager.getConnection(url)) {
            assertEquals(Arrays.asList("1"), query(reopened, "SELECT i FROM d.PUBLIC.t"));
        }
    }

    @Test
    public void connectionsAskedForAtOnceShareTheEngineOneOfThemOpens() throws Exception {
        try (Connection seeded = opened()) {
            assertNotNull(seeded);
        }
        DatabaseDriver.closeFileEngine(data.toString());
        final List<Thread> threads = new ArrayList<Thread>();
        final List<AtomicReference<Object>> outcomes = new ArrayList<AtomicReference<Object>>();
        for (int i = 0; i < 6; i++) {
            final AtomicReference<Object> outcome = new AtomicReference<Object>();
            outcomes.add(outcome);
            final Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (Connection connection = DriverManager.getConnection(url)) {
                        outcome.set(connection.unwrap(DatabaseEngine.class));
                        assertEquals(Arrays.asList("1"), query(connection, "SELECT i FROM d.PUBLIC.t"));
                    } catch (final Throwable failed) {
                        outcome.set(failed);
                    }
                }
            }, "connector-" + i);
            threads.add(thread);
        }
        for (final Thread thread : threads) {
            thread.start();
        }
        for (final Thread thread : threads) {
            BoundedWait.join(thread);
        }
        for (final AtomicReference<Object> outcome : outcomes) {
            if (outcome.get() instanceof Throwable) {
                throw new AssertionError("a connection failed", (Throwable) outcome.get());
            }
            assertSame(outcomes.get(0).get(), outcome.get(), "one engine for the directory");
        }
        assertNull(DatabaseDriver.closeFileEngine(dir.resolve("never").toString()));
    }

    @Test
    public void openingOneDirectoryDoesNotHoldUpAnother() throws Exception {
        try (Connection seeded = opened()) {
            assertNotNull(seeded);
        }
        DatabaseDriver.closeFileEngine(data.toString());
        final Path other = dir.resolve("other");
        Files.createDirectories(other.resolve("stages"));
        // The directory's place is held as the connection that opens it holds it while the engine starts.
        final FileEngineSlot place = new FileEngineSlot();
        final Field placesField = DatabaseDriver.class.getDeclaredField("FILE_ENGINES");
        placesField.setAccessible(true);
        @SuppressWarnings("unchecked")
        final Map<String, FileEngineSlot> places = (Map<String, FileEngineSlot>) placesField.get(null);
        synchronized (places) {
            assertNull(places.put(data.toFile().getCanonicalPath(), place), "the directory is closed");
        }
        final AtomicReference<Object> waited = new AtomicReference<Object>();
        final Thread waiter;
        synchronized (place) {
            // Another directory opens, is used and closes meanwhile.
            final AtomicReference<Throwable> elsewhereMet = new AtomicReference<Throwable>();
            final Thread elsewhere = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (Connection connection = DriverManager.getConnection("jdbc:frostlake:file:" + other);
                         Statement statement = connection.createStatement()) {
                        statement.execute("CREATE DATABASE e");
                    } catch (final Throwable failed) {
                        elsewhereMet.set(failed);
                    } finally {
                        try {
                            DatabaseDriver.closeFileEngine(other.toString());
                        } catch (final Throwable failed) {
                            elsewhereMet.compareAndSet(null, failed);
                        }
                    }
                }
            }, "elsewhere");
            elsewhere.start();
            BoundedWait.join(elsewhere);
            assertNull(elsewhereMet.get(), String.valueOf(elsewhereMet.get()));
            // A connection to the directory that is opening waits for its place.
            waiter = connecting("waiter", waited);
            BlockedThread.await(waiter, DatabaseDriver.class, "connectFile", null);
        }
        BoundedWait.join(waiter);
        if (waited.get() instanceof Throwable) {
            throw new AssertionError("the connection failed", (Throwable) waited.get());
        }
        try (Connection connection = (Connection) waited.get()) {
            assertEquals(Arrays.asList("1"), query(connection, "SELECT i FROM d.PUBLIC.t"));
        }
    }

    /** Starts a connection to the directory on a thread of its own, which keeps it open. */
    private Thread connecting(final String name, final AtomicReference<Object> outcome) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    outcome.set(DriverManager.getConnection(url));
                } catch (final Throwable failed) {
                    outcome.set(failed);
                }
            }
        }, name);
        thread.start();
        return thread;
    }
}
