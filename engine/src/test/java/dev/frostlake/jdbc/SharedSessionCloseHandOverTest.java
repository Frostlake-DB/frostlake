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

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.EngineAccess;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A connection that shares the engine's own session and is closed with a transaction open rolls it back alone:
 * where the first client asks for the engine's locks while the close waits for the engine's monitor, the rollback
 * runs under those locks, not on the monitor beside the requests that hold only the locks.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SharedSessionCloseHandOverTest {

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private DatabaseEngine engine;

    /** What the statement on the monitor calls: it stays here until the test lets it go on. */
    public static int hold(final int value) throws InterruptedException {
        reached.countDown();
        BoundedWait.await(release);
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        engine = new DatabaseEngine();
        assertTrue(engine.execute("CREATE DATABASE d").isSuccess());
        assertTrue(engine.execute("USE SCHEMA d.PUBLIC").isSuccess());
        assertTrue(engine.execute("CREATE TABLE t (v INT)").isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) throws Exception {
                return dev.frostlake.jdbc.SharedSessionCloseHandOverTest.hold(x); } } $$""").isSuccess());
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    /** Waits until a thread stands before a monitor in a method of the given name. */
    private static void awaitBlockedIn(final Thread thread, final String method) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (true) {
            if (thread.getState() == Thread.State.BLOCKED) {
                final StackTraceElement[] frames = thread.getStackTrace();
                if (frames.length > 0 && method.equals(frames[0].getMethodName())) {
                    return;
                }
            }
            if (System.nanoTime() > deadline || !thread.isAlive()) {
                fail("the thread \"" + thread.getName() + "\" never waited for the engine's monitor in " + method);
            }
            Thread.yield();
        }
    }

    private static Thread started(final String name, final Runnable work) {
        final Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    @Test
    public void theRollbackOfACloseThatWaitedForTheMonitorDoesNotRunBesideTheFirstClientsRequest() throws Exception {
        // A connection that shares the engine's session leaves a transaction open: no client has asked for the
        // engine's locks yet.
        final DirectConnection shared = new DirectConnection(engine, false);
        try (Statement statement = shared.createStatement()) {
            statement.execute("BEGIN");
            statement.execute("INSERT INTO d.PUBLIC.t VALUES (1)");
        }
        assertEquals(1, engine.getTransactionManager().getActiveTransactions().size());

        // A statement holds the engine's monitor; the close finds no locks and waits for the monitor; then the
        // first client asks for the locks, and waits for the monitor too.
        final Thread onMonitor = started("statement-on-the-monitor", new Runnable() {
            @Override
            public void run() {
                engine.execute("SELECT d.PUBLIC.hold(1)");
            }
        });
        BoundedWait.await(reached);
        final Thread closing = started("closing", new Runnable() {
            @Override
            public void run() {
                try {
                    shared.close();
                } catch (final SQLException refused) {
                    throw new IllegalStateException(refused);
                }
            }
        });
        awaitBlockedIn(closing, "endOwnTransaction");
        final CountDownLatch holdsEngine = new CountDownLatch(1);
        final CountDownLatch letGo = new CountDownLatch(1);
        final int[] open = {-1, -1};
        final Thread firstClient = started("first-client", new Runnable() {
            @Override
            public void run() {
                final EngineAccess locks = engine.access();
                locks.runAlone(new Runnable() {
                    @Override
                    public void run() {
                        // The engine is this request's alone from here to its end.
                        open[0] = engine.getTransactionManager().getActiveTransactions().size();
                        holdsEngine.countDown();
                        try {
                            BoundedWait.await(letGo);
                        } catch (final InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        open[1] = engine.getTransactionManager().getActiveTransactions().size();
                    }
                });
            }
        });
        awaitBlockedIn(firstClient, "access");

        release.countDown();
        BoundedWait.await(holdsEngine);
        // The close either rolled back on the monitor before the locks were made, or waits for the engine the
        // first client's request holds: it has ended, or it stands waiting for a lock.
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (closing.isAlive() && closing.getState() != Thread.State.WAITING) {
            if (System.nanoTime() > deadline) {
                fail("the close neither ended nor waited for the engine: " + closing.getState());
            }
            Thread.yield();
        }
        letGo.countDown();
        BoundedWait.join(firstClient);
        BoundedWait.join(closing);
        BoundedWait.join(onMonitor);

        assertEquals(open[0], open[1], "open transactions while the first client's request held the engine alone");
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "the close rolled back");
        assertEquals("0", String.valueOf(engine.executeQuery("SELECT COUNT(*) FROM d.PUBLIC.t").getRows().get(0)
            .getValue(0)));
    }
}
