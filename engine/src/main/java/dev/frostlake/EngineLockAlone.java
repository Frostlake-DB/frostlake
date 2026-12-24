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

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The hold of the engine's lock alone (see {@link EngineLock}). The hold is the JDK lock's own - what this class
 * inherits - so every count the lock tells of it is true, and a thread that waits for it stands in the JDK lock's
 * queue. A thread that does not hold the lock alone comes to the gate of the phases first (see
 * {@link EnginePhases}) and asks the JDK lock once it is past; it leaves the phase as it lets the last of its
 * holds go, or gives up. A thread that holds the lock alone takes it again at once.
 */
final class EngineLockAlone extends ReentrantReadWriteLock.WriteLock {

    private static final long serialVersionUID = 1L;

    private final transient EnginePhases phases;

    /**
     * @param lock   the engine's lock
     * @param phases the order it gives its holds in
     */
    EngineLockAlone(final EngineLock lock, final EnginePhases phases) {
        super(lock);
        this.phases = phases;
    }

    @Override
    public void lock() {
        if (isHeldByCurrentThread()) {
            super.lock();
            return;
        }
        try {
            phases.pass(EnginePhases.WITHOUT_END, false);
        } catch (final InterruptedException unreachable) {
            // A wait that no interrupt ends raises none.
            throw new IllegalStateException(unreachable);
        }
        boolean taken = false;
        try {
            super.lock();
            taken = true;
        } finally {
            past(taken);
        }
    }

    @Override
    public void lockInterruptibly() throws InterruptedException {
        if (isHeldByCurrentThread()) {
            super.lockInterruptibly();
            return;
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        phases.pass(EnginePhases.WITHOUT_END, true);
        boolean taken = false;
        try {
            super.lockInterruptibly();
            taken = true;
        } finally {
            past(taken);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Unlike the JDK lock's, it does not go past the readers that wait for a writer phase to end: it answers
     * false where the calling thread would have to wait for the next writer phase.
     */
    @Override
    public boolean tryLock() {
        if (isHeldByCurrentThread()) {
            return super.tryLock();
        }
        try {
            if (!phases.pass(0L, false)) {
                return false;
            }
        } catch (final InterruptedException unreachable) {
            // Nothing waits, so nothing is interrupted.
            throw new IllegalStateException(unreachable);
        }
        boolean taken = false;
        try {
            taken = super.tryLock();
        } finally {
            past(taken);
        }
        return taken;
    }

    @Override
    public boolean tryLock(final long timeout, final TimeUnit unit) throws InterruptedException {
        if (isHeldByCurrentThread()) {
            return super.tryLock(timeout, unit);
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        final long nanos = Math.max(0L, unit.toNanos(timeout));
        final long deadline = System.nanoTime() + nanos;
        if (!phases.pass(nanos, true)) {
            return false;
        }
        boolean taken = false;
        try {
            taken = super.tryLock(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } finally {
            past(taken);
        }
        return taken;
    }

    /** The calling thread, past the gate, asked the JDK lock: it has the lock, or is past no more. */
    private void past(final boolean taken) {
        if (taken) {
            phases.taken();
        } else {
            phases.left();
        }
    }

    @Override
    public void unlock() {
        super.unlock();
        if (!isHeldByCurrentThread()) {
            phases.left();
        }
    }

    /**
     * The engine's lock has no conditions: a thread that waited on one would let the lock go while the phases
     * still count it as past the gate, and keep every reader waiting.
     *
     * @return never
     * @throws UnsupportedOperationException always
     */
    @Override
    public Condition newCondition() {
        throw new UnsupportedOperationException("The engine's lock has no conditions");
    }
}
