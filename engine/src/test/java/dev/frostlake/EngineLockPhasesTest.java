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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The engine's lock gives the threads that wait for it their holds in phases: the writers that wait run one after
 * the other, then every reader that waits runs together. A writer takes the lock alone, a reader shares it.
 *
 * <p>Each case builds its queue one thread at a time - the lock itself tells when a thread stands where the case
 * wants it: at the gate of the phases, or past it in the queue of the threads that take the lock alone - and then
 * lets the holder go. What each thread found when it was given the lock tells the order.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
public class EngineLockPhasesTest {

    private static final long PATIENCE_MINUTES = 2;

    private final EngineLock lock = new EngineLock();
    private final EnginePhases phases = lock.phases();
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
    /** The threads in the order they were given the lock. */
    private final List<String> order = Collections.synchronizedList(new ArrayList<String>());
    /** How many writers have had the lock, counted by each while it holds it. */
    private final AtomicInteger writersDone = new AtomicInteger();
    /** How many threads share the lock now, counted by each while it shares it. */
    private final AtomicInteger sharing = new AtomicInteger();
    /** Lets the threads that keep the lock in a case go on to their ends. */
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<Thread> threads = new ArrayList<Thread>();

    @AfterEach
    public void tearDown() throws InterruptedException {
        release.countDown();
        for (final Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(30));
        }
    }

    private Thread started(final String name, final Runnable work) {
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
        threads.add(thread);
        thread.start();
        return thread;
    }

    /** A thread that takes the lock alone, tells that it has it, and keeps it while the latch says so. */
    private Thread writer(final String name, final CountDownLatch keep) {
        return started(name, new Runnable() {
            @Override
            public void run() {
                lock.writeLock().lock();
                try {
                    assertEquals(0, sharing.get(), "a thread shares the lock beside one that holds it alone");
                    order.add(name);
                    writersDone.incrementAndGet();
                    await(keep);
                } finally {
                    lock.writeLock().unlock();
                }
            }
        });
    }

    /** A thread that shares the lock, tells that it has it, and keeps it while the latch says so. */
    private Thread reader(final String name, final CountDownLatch keep) {
        return started(name, new Runnable() {
            @Override
            public void run() {
                lock.readLock().lock();
                sharing.incrementAndGet();
                try {
                    order.add(name);
                    await(keep);
                } finally {
                    sharing.decrementAndGet();
                    lock.readLock().unlock();
                }
            }
        });
    }

    private static void await(final CountDownLatch latch) {
        if (latch == null) {
            return;
        }
        try {
            assertTrue(latch.await(PATIENCE_MINUTES, TimeUnit.MINUTES), "the case never let the thread go on");
        } catch (final InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    /** Looks until a thread waits for the lock, at the gate or past it. */
    private void untilWaits(final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(PATIENCE_MINUTES);
        while (!lock.waits(thread)) {
            assertTrue(thread.isAlive(), "the thread \"" + thread.getName() + "\" ended where it should wait");
            assertTrue(System.nanoTime() < deadline, "the thread \"" + thread.getName() + "\" never came to wait");
            Thread.yield();
        }
    }

    /** Looks until a thread stands in the queue of the threads that take the lock alone: it is past the gate. */
    private void untilQueuedAlone(final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(PATIENCE_MINUTES);
        while (!lock.hasQueuedThread(thread)) {
            assertTrue(thread.isAlive(), "the thread \"" + thread.getName() + "\" ended where it should queue");
            assertTrue(System.nanoTime() < deadline, "the thread \"" + thread.getName() + "\" never queued");
            Thread.yield();
        }
    }

    /** Looks until a thread waits for the lock no more: it has it, or gave up. */
    private void untilWaitsNoMore(final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(PATIENCE_MINUTES);
        while (lock.waits(thread)) {
            assertTrue(System.nanoTime() < deadline, "the thread \"" + thread.getName() + "\" waits for good");
            Thread.yield();
        }
    }

    private void join(final Thread thread) throws InterruptedException {
        thread.join(TimeUnit.MINUTES.toMillis(PATIENCE_MINUTES));
        assertFalse(thread.isAlive(), "the thread \"" + thread.getName() + "\" did not end");
    }

    private void joinAll() throws InterruptedException {
        for (final Thread thread : threads) {
            join(thread);
        }
        assertNull(failure.get());
        assertStandsFree();
    }

    private void assertStandsFree() {
        assertEquals(0, phases.writersPast(), "writers past the gate");
        assertEquals(0, phases.writersAtGate(), "writers at the gate");
        assertEquals(0, phases.readersAtGate(), "readers at the gate");
        assertEquals(0, phases.readersEntering(), "readers that enter");
        assertTrue(lock.waiting().isEmpty(), "threads that wait: " + lock.waiting());
        assertFalse(lock.hasQueuedThreads());
        assertFalse(lock.isWriteLocked());
        assertEquals(0, lock.getReadLockCount());
    }

    /** A reader that waits at the gate. */
    private Thread readerAtGate(final String name, final CountDownLatch keep) {
        final int before = phases.readersAtGate();
        final Thread thread = reader(name, keep);
        untilWaits(thread);
        assertEquals(before + 1, phases.readersAtGate());
        assertFalse(lock.hasQueuedThread(thread), "a reader never stands in the queue of the lock itself");
        return thread;
    }

    /** A writer that is past the gate, queued for the lock. */
    private Thread writerPast(final String name, final CountDownLatch keep) {
        final int before = phases.writersPast();
        final Thread thread = writer(name, keep);
        untilQueuedAlone(thread);
        assertEquals(before + 1, phases.writersPast());
        assertTrue(lock.waits(thread));
        return thread;
    }

    /** A writer that waits at the gate for the next writer phase. */
    private Thread writerAtGate(final String name, final CountDownLatch keep) {
        final int before = phases.writersAtGate();
        final Thread thread = writer(name, keep);
        untilWaits(thread);
        assertEquals(before + 1, phases.writersAtGate());
        assertFalse(lock.hasQueuedThread(thread));
        return thread;
    }

    // ---- the order -------------------------------------------------------------------------------------------

    @Test
    public void theWritersThatWaitRunOneAfterTheOtherThenEveryReaderThatWaitsRunsTogether()
            throws InterruptedException {
        // A reader runs; behind it the queue W R R W R R W builds up in that order.
        lock.readLock().lock();
        final CountDownLatch together = new CountDownLatch(4);
        final List<Integer> writersBeforeReader = Collections.synchronizedList(new ArrayList<Integer>());
        final Runnable reading = new Runnable() {
            @Override
            public void run() {
                lock.readLock().lock();
                try {
                    writersBeforeReader.add(writersDone.get());
                    // Each keeps its share until all four have theirs: they run together or the case fails.
                    together.countDown();
                    await(together);
                } finally {
                    lock.readLock().unlock();
                }
            }
        };
        writerPast("w1", null);
        final Thread r1 = started("r1", reading);
        untilWaits(r1);
        final Thread r2 = started("r2", reading);
        untilWaits(r2);
        writerPast("w2", null);
        final Thread r3 = started("r3", reading);
        untilWaits(r3);
        final Thread r4 = started("r4", reading);
        untilWaits(r4);
        writerPast("w3", null);
        assertEquals(4, phases.readersAtGate());
        assertEquals(3, phases.writersPast());
        assertEquals(3, lock.getQueueLength(), "only the writers stand in the lock's own queue");
        assertEquals(1, lock.getReadLockCount(), "no reader went past a writer that waits");

        lock.readLock().unlock();
        joinAll();
        assertEquals(Arrays.asList("w1", "w2", "w3"), order);
        assertEquals(Arrays.asList(3, 3, 3, 3), writersBeforeReader, "every writer ran before any reader");
    }

    @Test
    public void aReaderThatArrivesInAReaderPhaseWithAWriterWaitingWaitsForTheNextReaderPhase()
            throws InterruptedException {
        final CountDownLatch keepFirst = new CountDownLatch(1);
        final Thread first = reader("first-reader", keepFirst);
        untilGiven(first, "first-reader");
        writerPast("writer", null);
        readerAtGate("late-reader", null);
        assertEquals(1, lock.getReadLockCount(), "the late reader does not share the lock with the first");
        keepFirst.countDown();
        joinAll();
        assertEquals(Arrays.asList("first-reader", "writer", "late-reader"), order);
    }

    @Test
    public void aReaderSharesAtOnceWhereNoWriterWaits() throws InterruptedException {
        final CountDownLatch keep = new CountDownLatch(1);
        final Thread first = reader("first-reader", keep);
        untilGiven(first, "first-reader");
        final Thread second = reader("second-reader", keep);
        untilGiven(second, "second-reader");
        assertEquals(2, lock.getReadLockCount());
        assertTrue(lock.waiting().isEmpty());
        keep.countDown();
        joinAll();
    }

    @Test
    public void aWriterThatArrivesWhileReadersRunWaitsForThoseReadersOnly() throws InterruptedException {
        final CountDownLatch keepFirst = new CountDownLatch(1);
        final Thread first = reader("running-reader", keepFirst);
        untilGiven(first, "running-reader");
        writerPast("writer", null);
        // A reader that comes after the writer waits for the next reader phase: the writer waits for one reader.
        readerAtGate("reader-behind", null);
        readerAtGate("another-reader-behind", null);
        keepFirst.countDown();
        joinAll();
        assertEquals("running-reader", order.get(0));
        assertEquals("writer", order.get(1));
    }

    @Test
    public void aWriterThatArrivesInAWriterPhaseJoinsItWhereNoReaderWaits() throws InterruptedException {
        lock.writeLock().lock();
        try {
            writerPast("first-writer", null);
            writerPast("second-writer", null);
            assertEquals(3, phases.writersPast());
            assertEquals(0, phases.writersAtGate());
        } finally {
            lock.writeLock().unlock();
        }
        joinAll();
        assertEquals(Arrays.asList("first-writer", "second-writer"), order);
    }

    @Test
    public void aWriterThatArrivesInAWriterPhaseReadersWaitForWaitsOneReaderPhase() throws InterruptedException {
        final CountDownLatch keepReader = new CountDownLatch(1);
        final Thread reader;
        final Thread writer;
        lock.writeLock().lock();
        try {
            reader = readerAtGate("reader", keepReader);
            // The phase that runs is closed: the reader waits for no writer that comes now.
            writer = writerAtGate("late-writer", null);
            assertEquals(1, phases.writersPast());
        } finally {
            lock.writeLock().unlock();
        }
        // The reader has its phase; the writer is let past behind it and waits for it in the lock's queue.
        untilGiven(reader, "reader");
        untilQueuedAlone(writer);
        assertEquals(Arrays.asList("reader"), order);
        // A reader that comes while the first still runs is of the next reader phase: the writer waits for one.
        readerAtGate("reader-of-the-next-phase", null);
        assertEquals(1, lock.getReadLockCount());
        keepReader.countDown();
        joinAll();
        assertEquals(Arrays.asList("reader", "late-writer", "reader-of-the-next-phase"), order);
    }

    @Test
    public void writersThatWaitedOneReaderPhaseRunBeforeTheReadersThatCameMeanwhile() throws InterruptedException {
        final CountDownLatch keepReaders = new CountDownLatch(1);
        final Thread firstLate;
        final Thread secondLate;
        lock.writeLock().lock();
        try {
            readerAtGate("reader-a", keepReaders);
            readerAtGate("reader-b", keepReaders);
            firstLate = writerAtGate("late-writer-1", null);
            secondLate = writerAtGate("late-writer-2", null);
        } finally {
            lock.writeLock().unlock();
        }
        untilQueuedAlone(firstLate);
        untilQueuedAlone(secondLate);
        assertEquals(2, lock.getReadLockCount(), "both readers that waited run together");
        readerAtGate("reader-c", null);
        keepReaders.countDown();
        joinAll();
        assertEquals(5, order.size());
        assertEquals("reader-c", order.get(4));
        assertTrue(order.subList(2, 4).containsAll(Arrays.asList("late-writer-1", "late-writer-2")), order.toString());
    }

    /** Looks until a thread has been given the lock and said so. */
    private void untilGiven(final Thread thread, final String name) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(PATIENCE_MINUTES);
        while (!order.contains(name)) {
            assertTrue(thread.isAlive(), "the thread \"" + name + "\" ended before it had the lock");
            assertTrue(System.nanoTime() < deadline, "the thread \"" + name + "\" never had the lock");
            Thread.yield();
        }
    }

    // ---- a thread that holds the lock already ----------------------------------------------------------------

    @Test
    public void aThreadThatSharesTheLockSharesItAgainPastAWriterThatWaits() throws InterruptedException {
        lock.readLock().lock();
        writerPast("writer", null);
        // It would wait for a writer that waits for it.
        lock.readLock().lock();
        assertEquals(2, lock.getReadHoldCount());
        assertTrue(lock.readLock().tryLock());
        assertTrue(lock.readLock().tryLock(1, TimeUnit.NANOSECONDS));
        lock.readLock().lockInterruptibly();
        assertEquals(5, lock.getReadHoldCount());
        for (int i = 0; i < 5; i++) {
            assertEquals(0, writersDone.get(), "the writer waits for the last share");
            lock.readLock().unlock();
        }
        joinAll();
        assertEquals(1, writersDone.get());
    }

    @Test
    public void aThreadThatHoldsTheLockAloneTakesItAgainAndSharesItUnderThatHold() throws InterruptedException {
        lock.writeLock().lock();
        readerAtGate("reader", null);
        writerAtGate("writer", null);
        lock.writeLock().lock();
        assertTrue(lock.writeLock().tryLock());
        assertTrue(lock.writeLock().tryLock(1, TimeUnit.NANOSECONDS));
        lock.writeLock().lockInterruptibly();
        assertEquals(5, lock.getWriteHoldCount());
        lock.readLock().lock();
        assertTrue(lock.readLock().tryLock());
        assertEquals(2, lock.getReadHoldCount());
        assertEquals(1, phases.writersPast(), "it is counted once however often it takes the lock");
        lock.readLock().unlock();
        lock.readLock().unlock();
        for (int i = 0; i < 5; i++) {
            assertTrue(order.isEmpty(), "nobody is let in before the last hold is let go");
            assertTrue(lock.isWriteLockedByCurrentThread());
            lock.writeLock().unlock();
        }
        joinAll();
        assertEquals(Arrays.asList("reader", "writer"), order);
    }

    @Test
    public void aThreadThatLetsItsHoldAloneGoKeepingAShareRunsWithTheReadersThatWaited()
            throws InterruptedException {
        final CountDownLatch keepReader = new CountDownLatch(1);
        lock.writeLock().lock();
        lock.readLock().lock();
        final Thread reader = readerAtGate("reader", keepReader);
        final Thread writer = writerAtGate("writer", null);
        lock.writeLock().unlock();
        // The share it kept is a reader's: the reader that waited runs beside it, the writer waits for both.
        untilGiven(reader, "reader");
        untilQueuedAlone(writer);
        assertEquals(1, lock.getReadHoldCount());
        assertEquals(2, lock.getReadLockCount());
        keepReader.countDown();
        join(reader);
        assertEquals(0, writersDone.get(), "the writer waits for the share that was kept");
        lock.readLock().unlock();
        joinAll();
        assertEquals(Arrays.asList("reader", "writer"), order);
    }

    // ---- leaving the wait ------------------------------------------------------------------------------------

    @Test
    public void aReaderInterruptedAtTheGateLeavesItAndTheWritersItKeptWaitingGoOn() throws InterruptedException {
        final AtomicBoolean interrupted = new AtomicBoolean();
        final Thread reader;
        final Thread writer;
        lock.writeLock().lock();
        try {
            reader = started("interruptible-reader", new Runnable() {
                @Override
                public void run() {
                    try {
                        lock.readLock().lockInterruptibly();
                        lock.readLock().unlock();
                    } catch (final InterruptedException left) {
                        interrupted.set(true);
                    }
                }
            });
            untilWaits(reader);
            assertEquals(1, phases.readersAtGate());
            // The writer is kept at the gate for the reader's sake alone.
            writer = writerAtGate("writer", null);
            reader.interrupt();
            join(reader);
            assertTrue(interrupted.get());
            assertFalse(lock.waits(reader));
            assertEquals(0, phases.readersAtGate());
            // No reader waits for the phase that runs any more: the writer joins it.
            untilQueuedAlone(writer);
            assertEquals(2, phases.writersPast());
        } finally {
            lock.writeLock().unlock();
        }
        joinAll();
        assertEquals(Arrays.asList("writer"), order);
    }

    @Test
    public void aWriterInterruptedAtTheGateLeavesIt() throws InterruptedException {
        final AtomicBoolean interrupted = new AtomicBoolean();
        final CountDownLatch keepReader = new CountDownLatch(1);
        lock.writeLock().lock();
        try {
            readerAtGate("reader", keepReader);
            final Thread writer = started("interruptible-writer", new Runnable() {
                @Override
                public void run() {
                    try {
                        lock.writeLock().lockInterruptibly();
                        lock.writeLock().unlock();
                    } catch (final InterruptedException left) {
                        interrupted.set(true);
                    }
                }
            });
            untilWaits(writer);
            assertEquals(1, phases.writersAtGate());
            writer.interrupt();
            join(writer);
            assertTrue(interrupted.get());
            assertFalse(lock.waits(writer));
            assertEquals(0, phases.writersAtGate());
            assertEquals(1, phases.writersPast());
        } finally {
            lock.writeLock().unlock();
        }
        keepReader.countDown();
        joinAll();
        assertEquals(Arrays.asList("reader"), order);
    }

    @Test
    public void aWriterInterruptedInTheQueueLeavesItAndTheReadersItKeptWaitingAreLetIn() throws InterruptedException {
        final AtomicBoolean interrupted = new AtomicBoolean();
        final CountDownLatch keepReaders = new CountDownLatch(1);
        final Thread running = reader("running-reader", keepReaders);
        untilGiven(running, "running-reader");
        final Thread writer = started("interruptible-writer", new Runnable() {
            @Override
            public void run() {
                try {
                    lock.writeLock().lockInterruptibly();
                    lock.writeLock().unlock();
                } catch (final InterruptedException left) {
                    interrupted.set(true);
                }
            }
        });
        untilQueuedAlone(writer);
        final Thread waiting = readerAtGate("reader-behind-the-writer", keepReaders);
        writer.interrupt();
        join(writer);
        assertTrue(interrupted.get());
        // With the last writer gone the readers at the gate have their phase, beside the reader that still runs.
        untilGiven(waiting, "reader-behind-the-writer");
        assertEquals(2, lock.getReadLockCount());
        assertEquals(0, phases.writersPast());
        keepReaders.countDown();
        joinAll();
    }

    @Test
    public void aWriterWhoseTimeIsOverLeavesTheQueueAsItFoundIt()
            throws InterruptedException {
        final CountDownLatch keepReaders = new CountDownLatch(1);
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch ask = new CountDownLatch(1);
        final AtomicReference<Boolean> taken = new AtomicReference<Boolean>();
        final Thread running = reader("running-reader", keepReaders);
        untilGiven(running, "running-reader");
        // Another writer keeps the readers at the gate while the timed one asks and gives up.
        final Thread patient = writerPast("patient-writer", null);
        final Thread waiting = readerAtGate("reader-behind-the-writers", null);
        final Thread timed = started("timed-writer", new Runnable() {
            @Override
            public void run() {
                try {
                    await(ask);
                    taken.set(lock.writeLock().tryLock(1, TimeUnit.MILLISECONDS));
                    asked.countDown();
                } catch (final InterruptedException unexpected) {
                    throw new IllegalStateException(unexpected);
                }
            }
        });
        ask.countDown();
        await(asked);
        assertEquals(Boolean.FALSE, taken.get(), "the reader that runs keeps the lock from it");
        assertFalse(lock.waits(timed));
        assertEquals(1, phases.writersPast(), "only the writer that still waits is past the gate");
        assertEquals(1, phases.readersAtGate(), "the reader waits on for the writer that is left");
        keepReaders.countDown();
        joinAll();
        assertEquals(Arrays.asList("running-reader", "patient-writer", "reader-behind-the-writers"), order);
        assertFalse(patient.isAlive());
        assertFalse(waiting.isAlive());
    }

    @Test
    public void aWriterThatAsksAMomentAtATimeKeepsNoReaderOutForGood() throws InterruptedException {
        final CountDownLatch keepReaders = new CountDownLatch(1);
        final Thread running = reader("running-reader", keepReaders);
        untilGiven(running, "running-reader");
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicInteger given = new AtomicInteger();
        // As a scheduled run takes the engine back: it asks for a moment, gives up, and asks again.
        final Thread asking = started("writer-that-asks-again", new Runnable() {
            @Override
            public void run() {
                try {
                    while (!stop.get()) {
                        if (lock.writeLock().tryLock(1, TimeUnit.MILLISECONDS)) {
                            given.incrementAndGet();
                            lock.writeLock().unlock();
                        }
                    }
                } catch (final InterruptedException unexpected) {
                    throw new IllegalStateException(unexpected);
                }
            }
        });
        // Whether the reader comes while the writer asks or between two asks, it shares the lock with the one
        // that runs: each time the writer gives up, the readers it kept at the gate are let in.
        final Thread late = reader("late-reader", keepReaders);
        untilGiven(late, "late-reader");
        assertEquals(2, lock.getReadLockCount());
        assertEquals(0, given.get(), "the lock was shared all the while");
        stop.set(true);
        join(asking);
        keepReaders.countDown();
        joinAll();
    }

    @Test
    public void aReaderWhoseTimeIsOverLeavesTheGate() throws InterruptedException {
        final Thread writer;
        lock.writeLock().lock();
        try {
            final AtomicReference<Boolean> shared = new AtomicReference<Boolean>();
            final Thread timed = started("timed-reader", new Runnable() {
                @Override
                public void run() {
                    try {
                        shared.set(lock.readLock().tryLock(1, TimeUnit.MILLISECONDS));
                    } catch (final InterruptedException unexpected) {
                        throw new IllegalStateException(unexpected);
                    }
                }
            });
            join(timed);
            assertEquals(Boolean.FALSE, shared.get());
            assertEquals(0, phases.readersAtGate());
            assertFalse(lock.waits(timed));
            // No reader waits: a writer that comes joins the phase that runs.
            writer = writerPast("writer", null);
        } finally {
            lock.writeLock().unlock();
        }
        join(writer);
        joinAll();
    }

    @Test
    public void aThreadThatWaitsWithoutEndWaitsThroughAnInterruptAndKeepsIt() throws InterruptedException {
        final AtomicBoolean readerStillInterrupted = new AtomicBoolean();
        final AtomicBoolean writerStillInterrupted = new AtomicBoolean();
        final Thread reader;
        final Thread writer;
        lock.writeLock().lock();
        try {
            reader = started("reader", new Runnable() {
                @Override
                public void run() {
                    lock.readLock().lock();
                    readerStillInterrupted.set(Thread.interrupted());
                    lock.readLock().unlock();
                }
            });
            untilWaits(reader);
            writer = started("writer", new Runnable() {
                @Override
                public void run() {
                    lock.writeLock().lock();
                    writerStillInterrupted.set(Thread.interrupted());
                    lock.writeLock().unlock();
                }
            });
            untilWaits(writer);
            reader.interrupt();
            writer.interrupt();
            // Neither left: a request that was canceled while it waits is refused when its turn comes.
            assertTrue(lock.waits(reader));
            assertTrue(lock.waits(writer));
            assertEquals(1, phases.readersAtGate());
            assertEquals(1, phases.writersAtGate());
        } finally {
            lock.writeLock().unlock();
        }
        joinAll();
        assertTrue(readerStillInterrupted.get(), "the interrupt is left for the reader's own work to find");
        assertTrue(writerStillInterrupted.get(), "the interrupt is left for the writer's own work to find");
    }

    @Test
    public void aThreadInterruptedBeforeItAsksIsNotGivenTheLockWhereItAskedToBeInterrupted() {
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, new Executable() {
            @Override
            public void execute() throws InterruptedException {
                lock.readLock().lockInterruptibly();
            }
        });
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, new Executable() {
            @Override
            public void execute() throws InterruptedException {
                lock.writeLock().tryLock(1, TimeUnit.SECONDS);
            }
        });
        assertFalse(Thread.currentThread().isInterrupted());
        assertStandsFree();
    }

    // ---- asking without waiting ------------------------------------------------------------------------------

    @Test
    public void askingWithoutWaitingGoesPastNobodyThatWaits() throws InterruptedException {
        // Free: either hold is given.
        assertTrue(lock.readLock().tryLock());
        assertTrue(lock.readLock().tryLock(), "a share beside its own");
        lock.readLock().unlock();
        // A writer waits for the share: a second reader is not let past it, without waiting or with a time.
        final Thread writer = writerPast("writer", null);
        final AtomicReference<Boolean> shared = new AtomicReference<Boolean>();
        final AtomicReference<Boolean> sharedInTime = new AtomicReference<Boolean>();
        final AtomicReference<Boolean> alone = new AtomicReference<Boolean>();
        final Thread asking = started("asking", new Runnable() {
            @Override
            public void run() {
                try {
                    shared.set(lock.readLock().tryLock());
                    sharedInTime.set(lock.readLock().tryLock(1, TimeUnit.MILLISECONDS));
                    alone.set(lock.writeLock().tryLock());
                } catch (final InterruptedException unexpected) {
                    throw new IllegalStateException(unexpected);
                }
            }
        });
        join(asking);
        assertEquals(Boolean.FALSE, shared.get());
        assertEquals(Boolean.FALSE, sharedInTime.get());
        assertEquals(Boolean.FALSE, alone.get(), "the lock is shared");
        assertEquals(1, phases.writersPast(), "a thread that asked and was given nothing is counted nowhere");
        assertEquals(0, phases.readersAtGate());
        lock.readLock().unlock();
        join(writer);
        // Free again.
        assertTrue(lock.writeLock().tryLock());
        assertEquals(1, phases.writersPast());
        lock.writeLock().unlock();
        joinAll();
    }

    @Test
    public void theLockHasNoConditions() {
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                lock.writeLock().newCondition();
            }
        });
        assertThrows(UnsupportedOperationException.class, new Executable() {
            @Override
            public void execute() {
                lock.readLock().newCondition();
            }
        });
    }

    @Test
    public void lettingGoOfALockThatIsNotHeldChangesNothing() {
        assertThrows(IllegalMonitorStateException.class, new Executable() {
            @Override
            public void execute() {
                lock.writeLock().unlock();
            }
        });
        assertThrows(IllegalMonitorStateException.class, new Executable() {
            @Override
            public void execute() {
                lock.readLock().unlock();
            }
        });
        assertStandsFree();
        lock.writeLock().lock();
        assertEquals(1, phases.writersPast());
        lock.writeLock().unlock();
        assertStandsFree();
    }
}
