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
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.task.TaskScheduler;
import dev.frostlake.transaction.TableLockGate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * What the engine does on a thread of its own - a task's scheduled run, an alert's evaluation - beside the first
 * client that asks for the engine's locks: work that found no lock and waits for the engine's monitor runs on the
 * monitor before the locks are made, and work that comes while they are being made runs under them. None runs
 * holding the monitor alone once there are locks, where it would run beside the requests that hold only the locks.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class EngineOwnWorkHandOverTest {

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

    /**
     * What the task's statement calls: it notes whether the run it is a statement of holds what excludes it, not the
     * statement alone - the monitor before the locks are made, and afterwards the engine as a scheduled run takes
     * it, whose statements regard the table locks of open transactions. A run that came to the monitor alone has
     * only its statement take the engine, and that statement writes through those locks.
     */
    public static int lookInRun(final int value) {
        final EngineAccess made = watched.accessIfMade();
        final boolean holds = made == null ? Thread.holdsLock(watched)
            : made.heldByCurrentThread() && TableLockGate.meetsLocks();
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
            public static int f(int x) { return dev.frostlake.EngineOwnWorkHandOverTest.hold(x); } } $$""")
            .isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.look(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.EngineOwnWorkHandOverTest.look(x); } } $$""")
            .isSuccess());
        assertTrue(engine.execute("""
            CREATE FUNCTION d.PUBLIC.look_in_run(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.EngineOwnWorkHandOverTest.lookInRun(x); } } $$""")
            .isSuccess());
        assertTrue(engine.execute("CREATE TABLE d.PUBLIC.seen (v INT)").isSuccess());
        assertTrue(engine.execute(
            "CREATE TASK d.PUBLIC.tk AS INSERT INTO d.PUBLIC.seen SELECT d.PUBLIC.look_in_run(5)").isSuccess());
        assertTrue(engine.execute("""
            CREATE ALERT d.PUBLIC.al SCHEDULE = '60 MINUTE'
            IF (EXISTS (SELECT 1 WHERE d.PUBLIC.look(7) = 7)) THEN INSERT INTO d.PUBLIC.seen VALUES (7)""")
            .isSuccess());
        assertNull(engine.accessIfMade(), "the engine starts on its monitor");
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        engine.shutdown();
    }

    private static Thread started(final String name, final Runnable work, final AtomicReference<Throwable> failure) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    work.run();
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** Waits until a thread stands before something another thread holds; fails where it ends first. */
    private static void awaitStanding(final Thread thread, final String ended) throws InterruptedException {
        for (int attempt = 0; attempt < 30000; attempt++) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.BLOCKED || state == Thread.State.WAITING) {
                return;
            }
            if (state == Thread.State.TERMINATED) {
                fail(ended);
            }
            Thread.sleep(2L);
        }
        fail("The thread \"" + thread.getName() + "\" never came to wait for the engine");
    }

    /** The engine's own work: a run of the task as its timer starts it. */
    private Runnable taskRun() {
        final Task task = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getTask("TK");
        return new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().executeTaskNow(TaskScheduler.schedulerKey("D", "PUBLIC", "TK"), task);
            }
        };
    }

    /** The engine's own work: an evaluation of the alert. */
    private Runnable alertEvaluation() {
        final Alert alert = engine.getCatalog().getDatabase("D").getSchema("PUBLIC").getAlertExact("AL");
        return new Runnable() {
            @Override
            public void run() {
                engine.getTaskScheduler().executeAlertNow("D", "PUBLIC", alert);
            }
        };
    }

    /**
     * The hand-over beside a statement on the monitor, with the engine's own work and the first client of the locks
     * both waiting behind it.
     *
     * @param ownWork   the engine's own work
     * @param workFirst whether the work comes to wait before the client asks for the locks
     * @param looks     how many times the work looks at what its thread holds
     */
    private void handOverBeside(final Runnable ownWork, final boolean workFirst, final int looks)
            throws InterruptedException {
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Thread holder = started("statement on the monitor", new Runnable() {
            @Override
            public void run() {
                engine.execute("SELECT d.PUBLIC.hold(1)");
            }
        }, failure);
        BoundedWait.await(reached);
        final Runnable ask = new Runnable() {
            @Override
            public void run() {
                engine.access();
            }
        };
        final Thread first = started(workFirst ? "work of the engine's own" : "first client of the locks",
            workFirst ? ownWork : ask, failure);
        awaitStanding(first, "what waits for the statement on the monitor ended beside it");
        final Thread second = started(workFirst ? "first client of the locks" : "work of the engine's own",
            workFirst ? ask : ownWork, failure);
        awaitStanding(second, "what waits for the statement on the monitor ended beside it");
        assertNull(engine.accessIfMade(), "the locks wait for the statement on the monitor");
        assertEquals(0, HELD.get() + UNHELD.get(), "nothing ran beside the statement on the monitor");
        release.countDown();
        BoundedWait.join(holder);
        BoundedWait.join(first);
        BoundedWait.join(second);
        assertNull(failure.get());
        assertNotNull(engine.accessIfMade());
        try (final DirectConnection connection = new DirectConnection(engine);
             final Statement statement = connection.createStatement();
             final ResultSet rows = statement.executeQuery("SELECT d.PUBLIC.look(3)")) {
            assertTrue(rows.next());
            assertEquals(3, rows.getInt(1));
        } catch (final SQLException failed) {
            fail(failed);
        }
        assertEquals(0, UNHELD.get(), "everything that ran held what statements exclude each other by");
        assertEquals(2 + looks, HELD.get());
    }

    /** What the work wrote, each value followed by a bar. */
    private String seen() throws SQLException {
        final StringBuilder out = new StringBuilder();
        try (final DirectConnection connection = new DirectConnection(engine);
             final Statement statement = connection.createStatement();
             final ResultSet rows = statement.executeQuery("SELECT v FROM d.PUBLIC.seen ORDER BY v")) {
            while (rows.next()) {
                out.append(rows.getString(1)).append('|');
            }
        }
        return out.toString();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void aTaskRunNeverHoldsTheMonitorAloneOnceTheLocksAreMade(final boolean workFirst)
            throws InterruptedException, SQLException {
        handOverBeside(taskRun(), workFirst, 1);
        assertEquals("5|", seen());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void anAlertsEvaluationNeverHoldsTheMonitorAloneOnceTheLocksAreMade(final boolean workFirst)
            throws InterruptedException, SQLException {
        handOverBeside(alertEvaluation(), workFirst, 1);
        assertEquals("7|", seen());
    }
}
