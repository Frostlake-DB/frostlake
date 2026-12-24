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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Many threads take the engine's lock every way it is taken - shared and alone, again under a hold, a share kept
 * past the hold alone, with a time, without waiting, open to an interrupt - while another thread interrupts them.
 * Every thread comes to the end of its rounds, so no wake-up was lost; no thread ever held the lock alone beside
 * another; and the lock stands free at the end, with no thread counted at its gate or past it.
 */
@Timeout(value = 10, unit = TimeUnit.MINUTES)
public class EngineLockPhasesStressTest {

    private static final int THREADS = 16;
    private static final int ROUNDS = 4000;
    private static final int WAYS = 10;
    private static final long MOMENT_NANOS = 50_000L;

    private final EngineLock lock = new EngineLock();
    private final EnginePhases phases = lock.phases();
    private final AtomicInteger alone = new AtomicInteger();
    private final AtomicInteger sharing = new AtomicInteger();
    private final AtomicLong held = new AtomicLong();
    private final AtomicLong givenUp = new AtomicLong();
    private final AtomicLong rounds = new AtomicLong();
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();

    /** What a thread does while it holds the lock alone: nobody else holds any of it. */
    private void holdsAlone() {
        assertEquals(1, alone.incrementAndGet(), "two threads hold the lock alone");
        assertEquals(0, sharing.get(), "a thread shares the lock beside one that holds it alone");
        held.incrementAndGet();
        assertEquals(0, alone.decrementAndGet());
    }

    /** What a thread does while it shares the lock: nobody holds it alone. */
    private void shares() {
        sharing.incrementAndGet();
        assertEquals(0, alone.get(), "a thread holds the lock alone beside one that shares it");
        held.incrementAndGet();
        sharing.decrementAndGet();
    }

    private void round(final int way) throws InterruptedException {
        switch (way) {
            case 0:
            case 1:
                lock.readLock().lock();
                shares();
                lock.readLock().unlock();
                break;
            case 2:
                lock.writeLock().lock();
                holdsAlone();
                lock.writeLock().unlock();
                break;
            case 3:
                lock.readLock().lock();
                lock.readLock().lock();
                shares();
                lock.readLock().unlock();
                lock.readLock().unlock();
                break;
            case 4:
                // A share taken under the hold alone and kept past it.
                lock.writeLock().lock();
                lock.writeLock().lock();
                holdsAlone();
                lock.readLock().lock();
                lock.writeLock().unlock();
                lock.writeLock().unlock();
                shares();
                lock.readLock().unlock();
                break;
            case 5:
                if (lock.writeLock().tryLock(MOMENT_NANOS, TimeUnit.NANOSECONDS)) {
                    holdsAlone();
                    lock.writeLock().unlock();
                } else {
                    givenUp.incrementAndGet();
                }
                break;
            case 6:
                if (lock.readLock().tryLock(MOMENT_NANOS, TimeUnit.NANOSECONDS)) {
                    shares();
                    lock.readLock().unlock();
                } else {
                    givenUp.incrementAndGet();
                }
                break;
            case 7:
                lock.writeLock().lockInterruptibly();
                holdsAlone();
                lock.writeLock().unlock();
                break;
            case 8:
                lock.readLock().lockInterruptibly();
                shares();
                lock.readLock().unlock();
                break;
            default:
                if (lock.writeLock().tryLock()) {
                    holdsAlone();
                    lock.writeLock().unlock();
                } else if (lock.readLock().tryLock()) {
                    shares();
                    lock.readLock().unlock();
                } else {
                    givenUp.incrementAndGet();
                }
                break;
        }
    }

    @Test
    public void threadsThatTakeTheLockEveryWayAllComeToTheirEndsAndLeaveItFree() throws InterruptedException {
        final List<Thread> workers = new ArrayList<Thread>();
        final AtomicBoolean done = new AtomicBoolean();
        final AtomicLong interruptedRounds = new AtomicLong();
        for (int i = 0; i < THREADS; i++) {
            final long seed = 7919L * (i + 1);
            final Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    final Random random = new Random(seed);
                    try {
                        for (int round = 0; round < ROUNDS; round++) {
                            try {
                                round(random.nextInt(WAYS));
                            } catch (final InterruptedException interrupted) {
                                // The round was given nothing: the thread left the wait it stood in.
                                interruptedRounds.incrementAndGet();
                            }
                            assertEquals(0, lock.getReadHoldCount(), "a share was left on the thread");
                            assertFalse(lock.isWriteLockedByCurrentThread(), "the lock was left on the thread");
                            rounds.incrementAndGet();
                        }
                    } catch (final Throwable failed) {
                        failure.compareAndSet(null, failed);
                    }
                }
            }, "phases-stress-" + i);
            worker.setDaemon(true);
            workers.add(worker);
        }
        final Thread interrupter = new Thread(new Runnable() {
            @Override
            public void run() {
                final Random random = new Random(104729L);
                while (!done.get()) {
                    workers.get(random.nextInt(THREADS)).interrupt();
                    Thread.yield();
                }
            }
        }, "phases-stress-interrupter");
        interrupter.setDaemon(true);
        for (final Thread worker : workers) {
            worker.start();
        }
        interrupter.start();
        try {
            for (final Thread worker : workers) {
                BoundedWait.join(worker);
            }
        } finally {
            done.set(true);
        }
        BoundedWait.join(interrupter);
        assertNull(failure.get());
        assertEquals((long) THREADS * ROUNDS, rounds.get());
        // Each round held the lock at least once, gave up, or was interrupted out of its wait; the round that
        // keeps a share past its hold alone held it twice.
        assertTrue(held.get() + givenUp.get() + interruptedRounds.get() >= rounds.get(),
            held.get() + " holds, " + givenUp.get() + " given up, " + interruptedRounds.get() + " interrupted");
        assertEquals(0, alone.get());
        assertEquals(0, sharing.get());
        assertEquals(0, phases.writersPast(), "writers past the gate");
        assertEquals(0, phases.writersAtGate(), "writers at the gate");
        assertEquals(0, phases.readersAtGate(), "readers at the gate");
        assertEquals(0, phases.readersEntering(), "readers that enter");
        assertTrue(lock.waiting().isEmpty(), "threads that wait: " + lock.waiting());
        assertFalse(lock.hasQueuedThreads());
        assertFalse(lock.isWriteLocked());
        assertEquals(0, lock.getReadLockCount());
    }

    @Test
    public void readersAndWritersThatNeverPauseBothComeToTheirEnds() throws InterruptedException {
        // Neither side keeps the other out: each thread's rounds are counted, and each comes to its last.
        final List<Thread> workers = new ArrayList<Thread>();
        for (int i = 0; i < THREADS; i++) {
            final boolean writes = i % 4 == 0;
            final Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        for (int round = 0; round < ROUNDS; round++) {
                            round(writes ? 2 : 0);
                            rounds.incrementAndGet();
                        }
                    } catch (final Throwable failed) {
                        failure.compareAndSet(null, failed);
                    }
                }
            }, (writes ? "phases-writer-" : "phases-reader-") + i);
            worker.setDaemon(true);
            workers.add(worker);
        }
        for (final Thread worker : workers) {
            worker.start();
        }
        for (final Thread worker : workers) {
            BoundedWait.join(worker);
        }
        assertNull(failure.get());
        assertEquals((long) THREADS * ROUNDS, rounds.get());
        assertEquals((long) THREADS * ROUNDS, held.get());
        assertEquals(0, phases.writersPast());
        assertEquals(0, phases.writersAtGate());
        assertEquals(0, phases.readersAtGate());
        assertEquals(0, phases.readersEntering());
        assertTrue(lock.waiting().isEmpty());
        assertFalse(lock.hasQueuedThreads());
    }
}
