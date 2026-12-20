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

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What waits for the engine's lock: a closed connection's statement, and a copy of the engine's state. */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class CloseWhileWaitingTest {

    @TempDir
    Path directory;

    private DatabaseEngine engine;
    private DirectConnection connection;
    private final CountDownLatch holding = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    public void setUp() throws InterruptedException {
        engine = new DatabaseEngine();
        engine.execute("CREATE DATABASE d");
        engine.execute("CREATE TABLE d.PUBLIC.t (k INT)");
        connection = new DirectConnection(engine);
        // Another request holds the engine alone until it is let go.
        background(new Runnable() {
            @Override
            public void run() {
                engine.access().runAlone(new Runnable() {
                    @Override
                    public void run() {
                        holding.countDown();
                        try {
                            release.await();
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
            }
        });
        holding.await();
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private static Thread background(final Runnable work) {
        final Thread thread = new Thread(work);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void awaitWaiting(final Thread thread) throws InterruptedException {
        while (thread.getState() != Thread.State.WAITING) {
            Thread.sleep(5);
        }
    }

    @Test
    public void aStatementThatWaitedWhileItsConnectionClosedDoesNotBegin() throws InterruptedException {
        final AtomicReference<String> outcome = new AtomicReference<String>();
        final Thread statement = background(new Runnable() {
            @Override
            public void run() {
                try {
                    connection.setMultiStatementCount(0);
                    connection.executeScoped("BEGIN; INSERT INTO d.PUBLIC.t VALUES (1)");
                    outcome.set("ran");
                } catch (final RuntimeException refused) {
                    outcome.set(refused.getMessage());
                }
            }
        });
        awaitWaiting(statement);
        final Thread closing = background(new Runnable() {
            @Override
            public void run() {
                try {
                    connection.close();
                } catch (final SQLException failed) {
                    throw new IllegalStateException(failed);
                }
            }
        });
        awaitWaiting(closing);
        release.countDown();
        statement.join();
        closing.join();
        assertTrue(outcome.get().contains("cancel"), outcome.get());
        assertEquals(0, engine.getTransactionManager().getActiveTransactions().size(), "transactions left open");
    }

    @Test
    public void aCopyOfTheEngineWaitsForTheRequestThatHoldsIt() throws InterruptedException {
        final AtomicReference<Object> copied = new AtomicReference<Object>();
        final Thread copying = background(new Runnable() {
            @Override
            public void run() {
                try {
                    engine.checkpointStateTo(directory);
                    copied.set(engine.cloneInstance());
                } catch (final IOException | ClassNotFoundException failed) {
                    copied.set(failed);
                }
            }
        });
        copying.join(400);
        assertTrue(copying.isAlive(), "the engine is held");
        release.countDown();
        copying.join();
        assertTrue(copied.get() instanceof DatabaseEngine, String.valueOf(copied.get()));
        ((DatabaseEngine) copied.get()).shutdown();
    }
}
