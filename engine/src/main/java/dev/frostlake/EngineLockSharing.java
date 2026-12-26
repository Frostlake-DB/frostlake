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
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The shared hold of the engine's lock (see {@link EngineLock}). The hold is the JDK lock's own - what this class
 * inherits - so every count the lock tells of it is true. A thread that holds nothing of the lock is given its
 * first share in the order of the phases (see {@link EnginePhases}); one that shares the lock already, or holds it
 * alone, shares it once more at once, as the JDK lock gives it.
 */
final class EngineLockSharing extends ReentrantReadWriteLock.ReadLock {

    private static final long serialVersionUID = 1L;

    private final EngineLock lock;
    private final transient EnginePhases phases;

    /**
     * @param lock   the engine's lock
     * @param phases the order it gives its holds in
     */
    EngineLockSharing(final EngineLock lock, final EnginePhases phases) {
        super(lock);
        this.lock = lock;
        this.phases = phases;
    }

    /** Whether the calling thread holds the lock already, so that the JDK lock gives it one more share at once. */
    private boolean holds() {
        return lock.getReadHoldCount() > 0 || lock.isWriteLockedByCurrentThread();
    }

    @Override
    public void lock() {
        if (holds()) {
            super.lock();
            return;
        }
        try {
            phases.share(EnginePhases.WITHOUT_END, false);
        } catch (final InterruptedException unreachable) {
            // A wait that no interrupt ends raises none.
            throw new IllegalStateException(unreachable);
        }
    }

    @Override
    public void lockInterruptibly() throws InterruptedException {
        if (holds()) {
            super.lockInterruptibly();
            return;
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        phases.share(EnginePhases.WITHOUT_END, true);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Unlike the JDK lock's, it does not go past a thread that waits to take the lock alone: it answers false
     * where the calling thread would have to wait for the next reader phase.
     */
    @Override
    public boolean tryLock() {
        if (holds()) {
            return super.tryLock();
        }
        try {
            return phases.share(0L, false);
        } catch (final InterruptedException unreachable) {
            // Nothing waits, so nothing is interrupted.
            throw new IllegalStateException(unreachable);
        }
    }

    @Override
    public boolean tryLock(final long timeout, final TimeUnit unit) throws InterruptedException {
        if (holds()) {
            return super.tryLock(timeout, unit);
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        return phases.share(Math.max(0L, unit.toNanos(timeout)), true);
    }
}
