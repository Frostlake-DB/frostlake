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

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An engine that shuts down while a session's statement runs lets it end, cancels it when it runs on, and saves only
 * what no statement changes meanwhile; beside a statement that does not end even then it keeps the save before.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class ShutdownBesideStatementTest {

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    @TempDir
    Path directory;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the statement calls: it stays here until the test lets it go on. */
    public static int hold(final int value) {
        reached.countDown();
        boolean interrupted = false;
        while (true) {
            try {
                BoundedWait.await(release);
                break;
            } catch (final InterruptedException stopped) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    /** What the running-on statement calls on each turn of its loop: it lets the test know it runs, and goes on. */
    public static int reach(final int value) {
        reached.countDown();
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        engine = open();
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1)", session);
        engine.execute("CREATE FUNCTION hold(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'H.f' AS $$ "
            + "class H { "
            + "public static int f(int x) { "
            + "return dev.frostlake.persistence.ShutdownBesideStatementTest.hold(x); } } $$", session);
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
    }

    private ConcurrentDatabaseEngine open() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "true");
        properties.setProperty(EngineConfig.PROP_PERSISTENCE_DIRECTORY, directory.toString());
        return new ConcurrentDatabaseEngine(new EngineConfig(properties));
    }

    private Thread inBackground(final String sql, final AtomicReference<Object> outcome) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.execute(sql, session);
                    outcome.set("done");
                } catch (final RuntimeException failed) {
                    outcome.set(failed.getMessage());
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private Thread shutDown() {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                engine.shutdown();
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private String countAfterRestart() {
        final ConcurrentDatabaseEngine again = open();
        try {
            return String.valueOf(again.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t", again.createSession())
                .getRows().get(0).getValue(0));
        } finally {
            again.shutdown();
        }
    }

    @Test
    public void aStatementThatEndsIsSaved() throws InterruptedException {
        final AtomicReference<Object> outcome = new AtomicReference<Object>();
        final Thread statement = inBackground("INSERT INTO t SELECT hold(2)", outcome);
        assertTrue(reached.await(60, TimeUnit.SECONDS), String.valueOf(outcome.get()));
        final Thread stopping = shutDown();
        stopping.join(500);
        assertTrue(stopping.isAlive(), "the engine waits for the statement");
        release.countDown();
        BoundedWait.join(stopping);
        BoundedWait.join(statement);
        assertEquals("done", outcome.get());
        assertEquals("2", countAfterRestart());
    }

    @Test
    public void aStatementThatRunsOnIsCanceled() throws InterruptedException {
        final AtomicReference<Object> outcome = new AtomicReference<Object>();
        engine.execute("CREATE FUNCTION reach(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'R.f' AS $$ "
            + "class R { "
            + "public static int f(int x) { "
            + "return dev.frostlake.persistence.ShutdownBesideStatementTest.reach(x); } } $$", session);
        final Thread statement = inBackground("BEGIN INSERT INTO t VALUES (2); LET n INT := 0; LOOP n := n + 1; "
            + "SELECT reach(:n); END LOOP; END", outcome);
        // The block has inserted its row and runs its loop before the engine shuts down.
        assertTrue(reached.await(60, TimeUnit.SECONDS), String.valueOf(outcome.get()));
        BoundedWait.join(shutDown());
        statement.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(statement.isAlive(), "the statement was canceled");
        assertTrue(String.valueOf(outcome.get()).contains("cancel"), String.valueOf(outcome.get()));
        assertEquals("2", countAfterRestart());
    }

    @Test
    public void besideAStatementThatDoesNotEndNothingIsSaved() throws InterruptedException {
        final AtomicReference<Object> outcome = new AtomicReference<Object>();
        inBackground("INSERT INTO t SELECT hold(2)", outcome);
        assertTrue(reached.await(60, TimeUnit.SECONDS), String.valueOf(outcome.get()));
        BoundedWait.join(shutDown());
        assertEquals(null, outcome.get(), "the engine stopped beside the statement");
        assertFalse(directory.resolve("CURRENT").toFile().exists(), "no save was written beside it");
    }
}
