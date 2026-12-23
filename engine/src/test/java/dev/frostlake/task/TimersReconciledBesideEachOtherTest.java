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

import dev.frostlake.BoundedWait;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.metastore.model.ScheduleType;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.TaskState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two statements that bring the task timers in line with the catalog beside each other - a USE or an ALTER SESSION
 * of one session, which shares the engine, and a DROP of another database's task, schema or database - leave no
 * timer armed for a task the catalog no longer holds: the statement that read the catalog before the drop does not
 * arm again what the dropping statement cancelled.
 *
 * <p>Engine internals - the scheduler is called directly, one caller stopped where it has read the task - so the
 * class is embedded-only. The schedule is an hour long: nothing here waits for a timer to fire.
 */
public class TimersReconciledBesideEachOtherTest {

    private static final String KEY = TaskScheduler.schedulerKey("TR_DB", "PUBLIC", "TK");

    private DatabaseEngine engine;
    private TaskScheduler scheduler;
    private Schema schema;
    private int idle;

    private final AtomicBoolean stopsTheNextReader = new AtomicBoolean();
    private final CountDownLatch readerStopped = new CountDownLatch(1);
    private final CountDownLatch readerGoesOn = new CountDownLatch(1);
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

    @BeforeEach
    public void setUp() {
        engine = new DatabaseEngine();
        scheduler = engine.getTaskScheduler();
        scheduler.start();
        idle = scheduler.pendingTimerCount();
        engine.execute("CREATE DATABASE tr_db");
        schema = engine.getCatalog().getDatabase("TR_DB").getSchema("PUBLIC");
        // A task whose name's first reader, once told to, stops until the test lets it go on: the scheduler reads
        // the name as it lists the tasks the catalog holds.
        final Task task = new Task("TK", "60 MINUTE", ScheduleType.MINUTES, "SELECT 1", "COMPUTE_WH") {
            @Override
            public String getName() {
                if (stopsTheNextReader.compareAndSet(true, false)) {
                    readerStopped.countDown();
                    try {
                        if (!readerGoesOn.await(300, TimeUnit.SECONDS)) {
                            failure.compareAndSet(null, new AssertionError("the stopped reader was never let go on"));
                        }
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.getName();
            }
        };
        schema.addTask(task);
        task.setState(TaskState.STARTED);
        scheduler.scheduleTask(KEY, task);
        assertTrue(scheduler.isScheduled(KEY));
    }

    @AfterEach
    public void tearDown() {
        readerGoesOn.countDown();
        engine.shutdown();
    }

    private Thread reconciling(final String name) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    scheduler.reconcile();
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
        thread.setDaemon(true);
        return thread;
    }

    /** Waits until the thread blocks on a lock or ends. */
    private static void awaitBlockedOrDone(final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.TERMINATED || state == Thread.State.BLOCKED) {
                return;
            }
            Thread.yield();
        }
    }

    @Test
    public void aTaskDroppedBesideAReadingOfTheCatalogStaysDisarmed() throws InterruptedException {
        // One statement lists the catalog's tasks, the started one among them, and stops there.
        final Thread reader = reconciling("reads-before-the-drop");
        stopsTheNextReader.set(true);
        reader.start();
        BoundedWait.await(readerStopped);
        // Another drops the task and brings the timers in line: it cancels the task's timer, at once or as soon
        // as the first lets it.
        schema.dropTask("TK");
        final Thread dropper = reconciling("drops-the-task");
        dropper.start();
        awaitBlockedOrDone(dropper);
        readerGoesOn.countDown();
        BoundedWait.join(reader);
        BoundedWait.join(dropper);
        assertNull(failure.get());
        assertFalse(scheduler.isScheduled(KEY));
        assertEquals(idle, scheduler.pendingTimerCount());
    }

    @Test
    public void aTaskTheCatalogKeepsKeepsItsTimer() throws InterruptedException {
        final Thread reader = reconciling("reads");
        stopsTheNextReader.set(true);
        reader.start();
        BoundedWait.await(readerStopped);
        final Thread other = reconciling("reads-beside");
        other.start();
        awaitBlockedOrDone(other);
        readerGoesOn.countDown();
        BoundedWait.join(reader);
        BoundedWait.join(other);
        assertNull(failure.get());
        assertTrue(scheduler.isScheduled(KEY));
        assertEquals(idle + 1, scheduler.pendingTimerCount());
    }
}
