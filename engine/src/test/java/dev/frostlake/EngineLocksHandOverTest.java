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
package dev.frostlake;

import dev.frostlake.jdbc.DirectConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The first client that asks an engine for its locks waits for the statements that still run on the engine's
 * monitor, and a statement that waited for the monitor meanwhile runs under the locks: no statement holds the
 * monitor alone once the locks are made, so none runs beside a statement that holds only the locks.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class EngineLocksHandOverTest {

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;
    private static volatile DatabaseEngine watched;
    private static final AtomicInteger HELD = new AtomicInteger();
    private static final AtomicInteger UNHELD = new AtomicInteger();

    private DatabaseEngine engine;

    /** What the statement on the monitor calls: it stays here until the test lets it go on. */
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
        return look(value);
    }

    /**
     * What every statement of the test calls as it runs: it notes whether its thread holds what statements exclude
     * each other by at that moment - the engine's locks once they are made, its monitor before.
     */
    public static int look(final int value) {
        final EngineAccess made = watched.accessIfMade();
        final boolean holds = made == null ? Thread.holdsLock(watched) : made.heldByCurrentThread();
        if (holds) {
            HELD.incrementAndGet();
        } else {
            UNHELD.incrementAndGet();
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        HELD.set(0);
        UNHELD.set(0);
        engine = new DatabaseEngine();
        watched = engine;
        assertTrue(engine.execute("CREATE DATABASE d").isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.EngineLocksHandOverTest.hold(x); } } $$""").isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.look(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.EngineLocksHandOverTest.look(x); } } $$""").isSuccess());
        assertNull(engine.accessIfMade(), "the engine starts on its monitor");
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private static Thread started(final String name, final Runnable work) {
        final Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Waits until a thread stands before a monitor another thread holds; fails where it ends first. */
    private static void awaitBlocked(final Thread thread, final String ended) throws InterruptedException {
        for (int attempt = 0; attempt < 30000; attempt++) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.BLOCKED) {
                return;
            }
            if (state == Thread.State.TERMINATED) {
                fail(ended);
            }
            Thread.sleep(2L);
        }
        fail("The thread \"" + thread.getName() + "\" never came to wait for the engine's monitor");
    }

    /** The hand-over beside a statement the given work runs on the monitor. */
    private void handOverBeside(final Runnable onMonitor) throws InterruptedException {
        final Thread holder = started("statement on the monitor", onMonitor);
        BoundedWait.await(reached);
        final Thread asking = started("first client of the locks", new Runnable() {
            @Override
            public void run() {
                engine.access();
            }
        });
        awaitBlocked(asking, "the engine's locks were made while a statement ran on its monitor");
        assertNull(engine.accessIfMade(), "the locks wait for the statement on the monitor");
        final Thread later = started("statement behind the monitor", new Runnable() {
            @Override
            public void run() {
                engine.execute("SELECT d.PUBLIC.look(2)");
            }
        });
        awaitBlocked(later, "a statement ran beside the one on the monitor");
        release.countDown();
        BoundedWait.join(holder);
        BoundedWait.join(asking);
        BoundedWait.join(later);
        assertNotNull(engine.accessIfMade());
        try (final DirectConnection connection = new DirectConnection(engine);
             final Statement statement = connection.createStatement();
             final ResultSet rows = statement.executeQuery("SELECT d.PUBLIC.look(3)")) {
            assertTrue(rows.next());
            assertEquals(3, rows.getInt(1));
        } catch (final SQLException failed) {
            fail(failed);
        }
        assertEquals(0, UNHELD.get(), "every statement held what statements exclude each other by");
        assertEquals(3, HELD.get());
    }

    @Test
    public void theLocksWaitForAStatementSentToTheEngine() throws InterruptedException {
        handOverBeside(new Runnable() {
            @Override
            public void run() {
                engine.execute("SELECT d.PUBLIC.hold(1)");
            }
        });
    }

    @Test
    public void theLocksWaitForAStatementOfAConnectionSharingTheEnginesSession() throws InterruptedException {
        final DirectConnection sharing = new DirectConnection(engine, false);
        handOverBeside(new Runnable() {
            @Override
            public void run() {
                try (final Statement statement = sharing.createStatement()) {
                    statement.execute("SELECT d.PUBLIC.hold(1)");
                } catch (final SQLException failed) {
                    throw new IllegalStateException(failed);
                }
            }
        });
    }
}
