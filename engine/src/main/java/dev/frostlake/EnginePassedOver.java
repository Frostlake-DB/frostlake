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

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A statement that waits for a database alone and the data, as the turn knows it (see {@link EngineWaitingTurn}):
 * how often it was passed over, and which lock it stands queued for now, so that a request that takes that lock
 * past it can say so.
 */
final class EnginePassedOver {

    /** How often the statement was passed over: by its own count, and by the requests that passed it. */
    private final AtomicInteger times = new AtomicInteger();

    /** The lock the statement is queued for now, or null: read by the threads that take a lock past those queued. */
    private volatile Object queuedFor;

    /** Whether the statement waits no more, and is given no turn from then on. Guarded by the turn's lock. */
    private boolean over;

    /**
     * The statement is about to wait for a lock, or has it.
     *
     * @param lock the lock it queues for, or null once it waits for none
     */
    void queuesFor(final Object lock) {
        queuedFor = lock;
    }

    /**
     * Whether the statement is queued for a lock.
     *
     * @param lock the lock
     * @return true from the moment it set out to wait for it until it has it
     */
    boolean isQueuedFor(final Object lock) {
        return queuedFor == lock;
    }

    /**
     * Counts one more time the statement was passed over.
     *
     * @return how often it was, this time included
     */
    int passedOver() {
        return times.incrementAndGet();
    }

    /**
     * Whether the statement waits no more.
     *
     * @return true once it has what it waited for, or gave up
     */
    boolean isOver() {
        return over;
    }

    /** The statement waits no more. */
    void over() {
        over = true;
    }
}
