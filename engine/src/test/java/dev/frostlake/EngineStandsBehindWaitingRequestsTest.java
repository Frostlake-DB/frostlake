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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Work that takes the engine alone several times in a row - the dynamic tables' sweep, one due table after the
 * other - lets the requests that waited have the engine in between. Among the threads that take it alone the
 * engine's lock is not fair: a thread that let it go and asked again at once could take it before a request still
 * queued. So the thread stands behind them first, and goes on once each request that waited has been given the
 * engine.
 *
 * <p>Each case holds the engine alone on the test's thread, as a refresh holds it, queues its requests behind
 * that, lets the engine go and stands behind them; what the lock tells when the thread comes back is that the
 * requests have it.
 */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
public class EngineStandsBehindWaitingRequestsTest {

    private ConcurrentDatabaseEngine concurrent;
    private DatabaseEngine engine;
    private EngineAccess access;
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
    /** Lets the requests that hold the engine in a case go on to their ends. */
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    public void setUp() {
        concurrent = new ConcurrentDatabaseEngine();
        engine = concurrent.getEngine();
        access = engine.access();
    }

    @AfterEach
    public void tearDown() {
        release.countDown();
        concurrent.shutdown();
    }

    private Thread started(final String name, final Runnable request) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    request.run();
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                }
            }
        }, name);
        thread.start();
        return thread;
    }

    /** A request that shares the engine once it has it, until the case lets it go on. */
    private Thread readerThatKeepsTheEngine() {
        final Thread reader = started("waiting-reader", new Runnable() {
            @Override
            public void run() {
                access.lockShared();
                try {
                    awaitRelease();
                } finally {
                    access.unlockShared();
                }
            }
        });
        EngineQueueWait.untilQueued(engine, reader);
        return reader;
    }

    private void awaitRelease() {
        try {
            assertTrue(release.await(2, TimeUnit.MINUTES), "the case never let the request go on");
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private void join(final Thread thread) throws InterruptedException {
        thread.join(TimeUnit.MINUTES.toMillis(2));
        assertFalse(thread.isAlive(), "the thread \"" + thread.getName() + "\" did not end");
        assertNull(failure.get());
    }

    @Test
    public void aRequestThatWaitedToShareTheEngineHasItFirst() throws InterruptedException {
        access.lockAlone();
        final Thread reader = readerThatKeepsTheEngine();
        access.unlockAlone();
        access.letWaitingIn();
        assertEquals(1, access.engineLock().getReadLockCount(), "the request shares the engine by now");
        release.countDown();
        join(reader);
    }

    @Test
    public void aRequestThatWaitedToTakeTheEngineAloneHasItFirst() throws InterruptedException {
        access.lockAlone();
        final Thread writer = started("waiting-writer", new Runnable() {
            @Override
            public void run() {
                access.lockAlone();
                try {
                    awaitRelease();
                } finally {
                    access.unlockAlone();
                }
            }
        });
        EngineQueueWait.untilQueued(engine, writer);
        access.unlockAlone();
        access.letWaitingIn();
        assertTrue(access.engineLock().isWriteLocked(), "the request holds the engine alone by now");
        assertFalse(access.engineLock().isWriteLockedByCurrentThread());
        release.countDown();
        join(writer);
    }

    @Test
    public void everyRequestThatWaitedHasTheEngineFirst() throws InterruptedException {
        access.lockAlone();
        final AtomicInteger read = new AtomicInteger();
        final Runnable reading = new Runnable() {
            @Override
            public void run() {
                access.lockShared();
                try {
                    read.incrementAndGet();
                } finally {
                    access.unlockShared();
                }
            }
        };
        final Thread first = started("first-reader", reading);
        EngineQueueWait.untilQueued(engine, first);
        final Thread second = started("second-reader", reading);
        EngineQueueWait.untilQueued(engine, second);
        final AtomicInteger readBeforeTheWriter = new AtomicInteger(-1);
        final Thread writer = started("writer-behind-them", new Runnable() {
            @Override
            public void run() {
                access.lockAlone();
                try {
                    readBeforeTheWriter.set(read.get());
                    awaitRelease();
                } finally {
                    access.unlockAlone();
                }
            }
        });
        EngineQueueWait.untilQueued(engine, writer);
        access.unlockAlone();
        access.letWaitingIn();
        // The last of the queue holds the engine: the two before it have read and let it go.
        assertTrue(access.engineLock().isWriteLocked());
        assertFalse(access.engineLock().isWriteLockedByCurrentThread());
        assertEquals(2, read.get());
        release.countDown();
        join(first);
        join(second);
        join(writer);
        assertEquals(2, readBeforeTheWriter.get());
    }

    @Test
    public void aThreadThatHoldsTheEngineStandsBehindNobody() throws InterruptedException {
        access.lockAlone();
        final Thread reader;
        try {
            reader = readerThatKeepsTheEngine();
            // It would wait for a request that waits for it.
            access.letWaitingIn();
            assertTrue(access.engineLock().waits(reader));
        } finally {
            access.unlockAlone();
        }
        release.countDown();
        join(reader);
    }

    @Test
    public void aThreadThatIsInterruptedGoesOn() throws InterruptedException {
        access.lockAlone();
        final Thread reader;
        try {
            reader = readerThatKeepsTheEngine();
            final AtomicBoolean stillInterrupted = new AtomicBoolean();
            final AtomicBoolean readerStillWaited = new AtomicBoolean();
            final Thread stopping = started("stopping-scheduler-thread", new Runnable() {
                @Override
                public void run() {
                    Thread.currentThread().interrupt();
                    access.letWaitingIn();
                    readerStillWaited.set(access.engineLock().waits(reader));
                    stillInterrupted.set(Thread.interrupted());
                }
            });
            join(stopping);
            assertTrue(readerStillWaited.get(), "the thread went on past the request that waits");
            assertTrue(stillInterrupted.get(), "the interrupt is left for the thread's own work to find");
        } finally {
            access.unlockAlone();
        }
        release.countDown();
        join(reader);
    }
}
