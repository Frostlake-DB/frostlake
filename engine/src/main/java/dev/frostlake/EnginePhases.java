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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The order in which the threads that wait for the engine's lock are given it (see {@link EngineLock}): in phases.
 * The writers that wait run one after the other, then every reader that waits runs together, and so on in turn. A
 * writer is a thread that takes the lock alone, a reader one that shares it.
 *
 * <p>This class gives no hold and keeps none apart: both are the JDK lock's, which it stands in front of as a gate.
 * A thread that holds nothing of the lock comes to the gate before it asks the JDK lock; one that holds the lock
 * already, alone or shared, asks the JDK lock at once, which never keeps such a thread waiting.
 *
 * <h2>What the gate does</h2>
 * <ul>
 * <li><b>A writer</b> is let past the gate - counted in {@code passed} - and then asks the JDK lock, in whose queue
 *     it waits for the readers that run and for the writers before it. It is kept at the gate instead while a
 *     reader phase is entering, and while readers wait at the gate and a writer has had the lock since the last
 *     reader phase: the writer phase that runs then is closed, and the writer is of the next.</li>
 * <li><b>A reader</b> takes its share at the gate, without waiting, where no writer is past the gate and none
 *     waits at it. Otherwise it waits at the gate for the next reader phase.</li>
 * <li><b>When the last writer past the gate lets go</b> (or gives up), every reader that waits at the gate is let
 *     in together: a reader phase. Until each of them has taken its share ({@code entering}) no writer is let
 *     past, so none of them finds the lock taken.</li>
 * <li><b>When the last of them has taken its share</b>, every writer that waits at the gate is let past together,
 *     and waits in the JDK lock's queue for those readers to end: the next writer phase.</li>
 * </ul>
 *
 * <h2>Invariants</h2>
 * All of the state is guarded by {@code gate}, which is held for a few instructions and never while a thread waits
 * for anything but the gate's own conditions; nothing is taken under it but a share of the JDK lock that is free.
 * <ol>
 * <li>No two threads hold what the JDK lock would not give them together: every hold is taken from it and given
 *     back to it. A fault in this class could keep a thread waiting, never let two in.</li>
 * <li>A thread asks the JDK lock for the hold alone, or has it, only while it is counted in {@code passed}
 *     (a thread that holds it already asks again uncounted).</li>
 * <li>A thread that holds nothing takes a share only under the gate, at a moment when {@code passed} is zero: no
 *     thread holds the lock alone or asks for it, so the share is given at once. Hence no reader ever stands in the
 *     JDK lock's queue: that queue holds writers only, which is what lets them run one after the other.</li>
 * <li>While {@code entering} is above zero {@code passed} is zero: no writer passes while a reader phase enters.</li>
 * <li>Every change of the state ends in {@link #settle()}, after which: while no writer is past the gate and no
 *     reader phase is entering, nobody waits at the gate. A thread that waits at the gate therefore waits for a
 *     writer to let go, for a reader to take the share it was let in for, or for a waiter to give up - each of
 *     which settles again. No wake-up is lost.</li>
 * </ol>
 *
 * <h2>How long a thread waits</h2>
 * <ul>
 * <li>A reader that arrives while writers wait or run waits for the readers that run at that moment, if any, and
 *     for one writer phase: the writers that asked before the first of them was given the lock, each once, and
 *     those that joined while no reader waited - none after this reader came to wait once the phase runs. Then it
 *     runs, with every other reader that waits.</li>
 * <li>A writer that arrives while readers run waits for those readers - a reader that arrives later waits for the
 *     next reader phase - and for the writers of its phase that the JDK lock gives the hold first. A writer that
 *     arrives in a writer phase joins it where no reader waits; where readers wait it waits for the rest of that
 *     phase, for one reader phase - the readers that wait when the phase ends, and those let in while they
 *     enter - and then for the writers of its own phase before it.</li>
 * <li>Among the writers of one phase the order is the JDK lock's, which is not fair: one that asks at the moment
 *     the lock is let go may take it before those queued. A phase that readers wait for takes no new writer, so
 *     each of its writers is given the lock.</li>
 * </ul>
 *
 * <h2>Leaving the wait</h2>
 * A thread that gives up - its time is over, or it is interrupted where it asked to be - leaves the count it stood
 * in under the gate and settles, so whoever waited for it moves on. A thread that was let in or let past by the
 * time it gives up goes on: a reader takes its share, a writer asks the JDK lock once more, which answers for
 * the interrupt or the time, and leaves the count if that gives it nothing.
 */
final class EnginePhases {

    /** How long a thread waits that waits until it is given the lock. */
    static final long WITHOUT_END = -1L;

    /** Guards every field below. */
    private final ReentrantLock gate = new ReentrantLock();
    private final Condition readersLetIn = gate.newCondition();
    private final Condition writersLetPast = gate.newCondition();

    /** The JDK lock's own share, taken under the gate where it is free. */
    private final Lock share;

    /** The writers past the gate: the one that holds the lock alone, and those that ask the JDK lock for it. */
    private int passed;

    /** Whether a writer has been given the lock since the last reader phase was let in: the writer phase runs. */
    private boolean running;

    /** The writers that wait at the gate, for the next writer phase. */
    private int heldWriters;

    /** The readers that wait at the gate, for the next reader phase. */
    private int heldReaders;

    /** The readers of the reader phase let in last that have not taken their share yet. */
    private int entering;

    /** How many reader phases were let in: a reader that waits at the gate is let in once it moves. */
    private long readerPhases;

    /** How many times the writers at the gate were let past: a writer that waits there is past once it moves. */
    private long writerPhases;

    /** Whether readers were let in after the last writer was let past: then the writers at the gate go next. */
    private boolean readersWentLast;

    /** The threads that asked for the lock and do not have it yet, at the gate or in the JDK lock's queue. */
    private final Set<Thread> asking = ConcurrentHashMap.newKeySet();

    /**
     * @param share the JDK lock's own shared hold
     */
    EnginePhases(final Lock share) {
        this.share = share;
    }

    /**
     * A thread that holds nothing of the lock shares it: at once where no writer waits or runs, otherwise with the
     * next reader phase.
     *
     * @param nanos         how long it waits at most, {@link #WITHOUT_END} for until it shares, zero for not at all
     * @param interruptibly whether an interrupt ends a wait without end; one of a set time always ends by it
     * @return whether the thread shares the lock now
     * @throws InterruptedException where the thread was interrupted while it waited, and nothing was given to it
     */
    boolean share(final long nanos, final boolean interruptibly) throws InterruptedException {
        final Thread thread = Thread.currentThread();
        gate.lock();
        try {
            if (passed == 0 && heldWriters == 0) {
                takeShare();
                return true;
            }
            if (nanos == 0L) {
                return false;
            }
            final long arrivedIn = readerPhases;
            heldReaders++;
            asking.add(thread);
            InterruptedException interrupted = null;
            try {
                long left = nanos;
                while (arrivedIn == readerPhases && (nanos < 0L || left > 0L)) {
                    if (nanos >= 0L) {
                        left = readersLetIn.awaitNanos(left);
                    } else if (interruptibly) {
                        readersLetIn.await();
                    } else {
                        readersLetIn.awaitUninterruptibly();
                    }
                }
            } catch (final InterruptedException ended) {
                interrupted = ended;
            }
            asking.remove(thread);
            if (arrivedIn == readerPhases) {
                // It gives up: whoever waited for the readers at the gate waits for one less.
                heldReaders--;
                settle();
                if (interrupted != null) {
                    throw interrupted;
                }
                return false;
            }
            // Let in, whatever else ended the wait: its share is there to be taken.
            try {
                takeShare();
            } finally {
                entering--;
                settle();
            }
            if (interrupted != null) {
                thread.interrupt();
            }
            return true;
        } finally {
            gate.unlock();
        }
    }

    /** Takes the share under the gate, at a moment when no thread holds the lock alone or asks for it. */
    private void takeShare() {
        if (!share.tryLock()) {
            throw new IllegalStateException(
                "The engine's lock is held alone where no request was let past to take it");
        }
    }

    /**
     * A thread that holds nothing of the lock sets out to take it alone: it is past the gate - and has the JDK lock
     * to ask - at once where no reader phase is entering and no closed writer phase runs, otherwise with the next
     * writer phase. A thread that is past ends in {@link #taken()} or in {@link #left()}.
     *
     * @param nanos         how long it waits at most, {@link #WITHOUT_END} for until it is past, zero for not at all
     * @param interruptibly whether an interrupt ends a wait without end; one of a set time always ends by it
     * @return whether the thread is past the gate
     * @throws InterruptedException where the thread was interrupted while it waited, and was not let past
     */
    boolean pass(final long nanos, final boolean interruptibly) throws InterruptedException {
        final Thread thread = Thread.currentThread();
        gate.lock();
        try {
            if (entering == 0 && (heldReaders == 0 || !running)) {
                passed++;
                readersWentLast = false;
                asking.add(thread);
                return true;
            }
            if (nanos == 0L) {
                return false;
            }
            final long arrivedIn = writerPhases;
            heldWriters++;
            asking.add(thread);
            InterruptedException interrupted = null;
            try {
                long left = nanos;
                while (arrivedIn == writerPhases && (nanos < 0L || left > 0L)) {
                    if (nanos >= 0L) {
                        left = writersLetPast.awaitNanos(left);
                    } else if (interruptibly) {
                        writersLetPast.await();
                    } else {
                        writersLetPast.awaitUninterruptibly();
                    }
                }
            } catch (final InterruptedException ended) {
                interrupted = ended;
            }
            if (arrivedIn == writerPhases) {
                // It gives up: the readers at the gate, or the writers there, wait for one writer less.
                asking.remove(thread);
                heldWriters--;
                settle();
                if (interrupted != null) {
                    throw interrupted;
                }
                return false;
            }
            // Let past, and counted so: the JDK lock answers for the interrupt, and for the time that is left.
            if (interrupted != null) {
                thread.interrupt();
            }
            return true;
        } finally {
            gate.unlock();
        }
    }

    /** A writer that was let past has the lock: the writer phase runs, and takes no writer readers wait for. */
    void taken() {
        gate.lock();
        try {
            running = true;
            asking.remove(Thread.currentThread());
        } finally {
            gate.unlock();
        }
    }

    /**
     * A writer that was let past is past no more: it let the lock go, or gave up asking the JDK lock for it. With
     * the last of them the writer phase ends, and every reader at the gate is let in.
     */
    void left() {
        gate.lock();
        try {
            asking.remove(Thread.currentThread());
            passed--;
            if (passed == 0) {
                running = false;
            }
            settle();
        } finally {
            gate.unlock();
        }
    }

    /**
     * Moves whoever need not wait at the gate as the state stands. Called under the gate after every change.
     */
    private void settle() {
        if (entering > 0) {
            // A reader phase is entering: nothing moves until each of its readers has its share.
            return;
        }
        if (passed > 0) {
            // A writer phase is past the gate. The writers at the gate join it where that keeps no reader waiting
            // longer than its one phase: no reader waits, or no writer of the phase has had the lock yet.
            if (heldWriters > 0 && (heldReaders == 0 || !running)) {
                letWritersPast();
            }
            return;
        }
        // No writer is past the gate. Where readers and writers both wait they go in turn.
        if (heldReaders > 0 && (heldWriters == 0 || !readersWentLast)) {
            entering = heldReaders;
            heldReaders = 0;
            readerPhases++;
            readersWentLast = true;
            readersLetIn.signalAll();
        } else if (heldWriters > 0) {
            letWritersPast();
        }
    }

    private void letWritersPast() {
        passed += heldWriters;
        heldWriters = 0;
        writerPhases++;
        readersWentLast = false;
        writersLetPast.signalAll();
    }

    /**
     * The threads that asked for the lock and have not been given it, at the gate or in the JDK lock's queue.
     *
     * @return the threads, a reading of the moment
     */
    Collection<Thread> waiting() {
        return new ArrayList<Thread>(asking);
    }

    /**
     * Whether a thread asked for the lock and has not been given it. A thread counts from the moment the gate
     * knows of it - the requests that arrive after that are ordered behind it as the phases say - until it holds
     * the lock or gave up.
     *
     * @param thread the thread
     * @return true while it waits
     */
    boolean waits(final Thread thread) {
        return asking.contains(thread);
    }

    /**
     * How many writers are past the gate: the one that holds the lock alone and those queued for it.
     *
     * @return the count, a reading of the moment
     */
    int writersPast() {
        gate.lock();
        try {
            return passed;
        } finally {
            gate.unlock();
        }
    }

    /**
     * How many writers wait at the gate for the next writer phase.
     *
     * @return the count, a reading of the moment
     */
    int writersAtGate() {
        gate.lock();
        try {
            return heldWriters;
        } finally {
            gate.unlock();
        }
    }

    /**
     * How many readers of the reader phase let in last have not taken their share yet.
     *
     * @return the count, a reading of the moment
     */
    int readersEntering() {
        gate.lock();
        try {
            return entering;
        } finally {
            gate.unlock();
        }
    }

    /**
     * How many readers wait at the gate for the next reader phase.
     *
     * @return the count, a reading of the moment
     */
    int readersAtGate() {
        gate.lock();
        try {
            return heldReaders;
        } finally {
            gate.unlock();
        }
    }
}
