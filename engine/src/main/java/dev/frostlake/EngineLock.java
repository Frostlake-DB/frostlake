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

import java.util.Collection;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * The engine's lock: shared by the requests that leave the catalog as it is, taken alone by one that may change
 * anything. It is a JDK read-write lock - its holds, its hold counts and its exclusion are that lock's, reentrant
 * as there: a thread that shares it shares it again, one that holds it alone takes it again or shares it under
 * that hold, and may let the hold alone go keeping the share - whose waiting threads are given it in phases (see
 * {@link EnginePhases}, which states the order, its invariants and how long each side waits): the writers that
 * wait run one after the other, then every reader that waits runs together.
 *
 * <p>The JDK lock's own order would be the order of arrival, group by group: with writers that hold the lock for
 * milliseconds queued between readers that hold it for seconds, each writer let through only the few readers
 * queued before the next writer, and a server with many processors ran two or three queries at a time.
 *
 * <p>What the lock tells of its queue: {@link #hasQueuedThreads()} and {@link #hasQueuedThread(Thread)} are the
 * JDK lock's and see its queue, where only threads that wait to take the lock alone stand - so a request that
 * shares the lock learns from them that one waits to take it alone. A thread that waits for a phase stands at the
 * gate, not in that queue: {@link #waiting()} and {@link #waits(Thread)} tell both.
 *
 * <p>The lock has no conditions, and its untimed {@code tryLock} does not go past the threads that wait (see
 * {@link EngineLockSharing#tryLock()}, {@link EngineLockAlone#tryLock()}).
 */
final class EngineLock extends ReentrantReadWriteLock {

    private static final long serialVersionUID = 1L;

    /** The order the holds are given in, over the JDK lock's own shared hold. */
    private final transient EnginePhases phases = new EnginePhases(super.readLock());
    private final EngineLockSharing sharing = new EngineLockSharing(this, phases);
    private final EngineLockAlone alone = new EngineLockAlone(this, phases);

    @Override
    public ReentrantReadWriteLock.ReadLock readLock() {
        return sharing;
    }

    @Override
    public ReentrantReadWriteLock.WriteLock writeLock() {
        return alone;
    }

    /**
     * The threads that wait for the lock at this moment, to share it or to take it alone: what work that takes
     * the engine alone several times in a row reads to let the requests that waited in between two of them (see
     * {@link ExclusiveEngineLock#standBehindWaiting}).
     *
     * @return the threads, a reading of the moment
     */
    Collection<Thread> waiting() {
        return phases.waiting();
    }

    /**
     * Whether a thread asked for the lock, to share it or to take it alone, and has not been given it. From the
     * moment this is true the requests that arrive are ordered behind the thread as the phases say.
     *
     * @param thread the thread
     * @return true while it waits
     */
    boolean waits(final Thread thread) {
        return phases.waits(thread);
    }

    /**
     * The order the lock gives its holds in, for what looks at where the waiting threads stand.
     *
     * @return the phases
     */
    EnginePhases phases() {
        return phases;
    }
}
