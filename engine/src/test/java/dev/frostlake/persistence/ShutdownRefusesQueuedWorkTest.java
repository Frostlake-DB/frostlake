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

package dev.frostlake.persistence;

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.EngineAccess;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement that waits for the engine while the engine shuts down does not run once the shutdown lets go of it: it
 * is refused, and neither the tables nor the log a restart reads hold anything of it. The shutdown is held in the
 * middle, holding the engine, by holding the log it closes. On an engine used alone and behind sessions, in both
 * lock modes.
 */
public class ShutdownRefusesQueuedWorkTest {

    @TempDir
    Path dir;

    private EngineConfig walConfig(final boolean parallelWrites) {
        final EngineConfig cfg = new EngineConfig();
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        cfg.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
        cfg.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return cfg;
    }

    /** The log an engine closes as it shuts down. */
    private static Object logOf(final DatabaseEngine engine) throws Exception {
        final Field walField = DatabaseEngine.class.getDeclaredField("wal");
        walField.setAccessible(true);
        return walField.get(engine);
    }

    private static Thread start(final String name, final Runnable work, final AtomicReference<Throwable> met) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    work.run();
                } catch (final Throwable raised) {
                    met.set(raised);
                }
            }
        }, name);
        thread.start();
        return thread;
    }

    /** What an engine recovering from the log holds of the table, with no replay failing. */
    private List<String> recovered(final boolean parallelWrites) {
        final DatabaseEngine recovered = new DatabaseEngine(walConfig(parallelWrites));
        try {
            assertTrue(recovered.getWalReplayFailures().isEmpty(), String.valueOf(recovered.getWalReplayFailures()));
            final List<String> values = new ArrayList<String>();
            for (final Row row : recovered.executeQuery("SELECT i FROM d.PUBLIC.t ORDER BY i").getRows()) {
                values.add(String.valueOf(row.getValue(0)));
            }
            return values;
        } finally {
            recovered.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementSentToTheEngineItselfIsRefused(final boolean parallelWrites) throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final DatabaseEngine engine = new DatabaseEngine(walConfig(parallelWrites));
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)");
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
        final AtomicReference<Throwable> shutdownMet = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
        final Thread shutdown;
        final Thread waiting;
        synchronized (logOf(engine)) {
            shutdown = start("shutdown", new Runnable() {
                @Override
                public void run() {
                    engine.shutdown();
                }
            }, shutdownMet);
            BlockedThread.await(shutdown, DatabaseEngine.class, "shutDownAlone", null);
            waiting = start("waiting", new Runnable() {
                @Override
                public void run() {
                    engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)");
                }
            }, met);
            BlockedThread.await(waiting, DatabaseEngine.class, "execute", "executeStatement");
        }
        BoundedWait.join(shutdown);
        BoundedWait.join(waiting);
        assertNull(shutdownMet.get(), String.valueOf(shutdownMet.get()));
        assertNotNull(met.get(), "the statement is refused");
        assertEquals(IllegalStateException.class, met.get().getClass());
        assertEquals(DatabaseEngine.SHUT_DOWN_REFUSAL, met.get().getMessage());
        assertEquals(1, engine.getStorageEngine().getTableStorage("D.PUBLIC.T").rowCountNow());
        assertEquals(Arrays.asList("1"), recovered(parallelWrites));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionsStatementIsRefused(final boolean parallelWrites) throws Exception {
        Files.createDirectories(dir.resolve("stages"));
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine(walConfig(parallelWrites));
        final SessionContext session = engine.createSession();
        final SessionContext other = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("CREATE TABLE d.PUBLIC.t (i INT)", session);
        engine.execute("INSERT INTO d.PUBLIC.t VALUES (1)", session);
        final AtomicReference<Throwable> shutdownMet = new AtomicReference<Throwable>();
        final AtomicReference<Throwable> met = new AtomicReference<Throwable>();
        final Thread shutdown;
        final Thread waiting;
        synchronized (logOf(engine.getEngine())) {
            shutdown = start("shutdown", new Runnable() {
                @Override
                public void run() {
                    engine.shutdown();
                }
            }, shutdownMet);
            BlockedThread.await(shutdown, DatabaseEngine.class, "shutDownAlone", null);
            waiting = start("waiting", new Runnable() {
                @Override
                public void run() {
                    engine.execute("INSERT INTO d.PUBLIC.t VALUES (2)", other);
                }
            }, met);
            BlockedThread.await(waiting, EngineAccess.class, "run", null);
        }
        BoundedWait.join(shutdown);
        BoundedWait.join(waiting);
        assertNull(shutdownMet.get(), String.valueOf(shutdownMet.get()));
        assertNotNull(met.get(), "the statement is refused");
        assertEquals(DatabaseEngine.SHUT_DOWN_REFUSAL, met.get().getMessage());
        assertEquals(1, engine.getEngine().getStorageEngine().getTableStorage("D.PUBLIC.T").rowCountNow());
        assertEquals(Arrays.asList("1"), recovered(parallelWrites));
    }
}
