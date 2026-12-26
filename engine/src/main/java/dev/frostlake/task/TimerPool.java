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

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;

/**
 * The threads a scheduler's timers fire on: {@link #BASE_THREADS} of them, and one more for each run that waits
 * for a lock on one of them, up to a bound. A wait may last as long as another session's transaction stays open,
 * so without the thread more, as many waiting runs as the pool has threads would keep every other timer from
 * firing; without the bound, as many threads would stand parked as tasks and alerts are started.
 *
 * <p>Past the bound a run that comes to wait takes no thread more: it waits on the thread it runs on, and the
 * timers that fall due meanwhile fire on the threads still free, later ones once a waiting run goes on. The pool
 * counts the waiting runs themselves, so the threads it keeps follow the count down as it followed it up.
 */
final class TimerPool extends ScheduledThreadPoolExecutor {

    /** How many threads the timers fire on while no run waits for a lock. */
    static final int BASE_THREADS = 4;

    /** Held while the count of waiting runs, the bound and the threads kept for them change together. */
    private final Object sizing = new Object();
    /** How many runs wait for a lock on a thread of this pool now. */
    private int waiting;
    /** The most threads the pool keeps, the waiting runs' included. */
    private int mostThreads;

    /**
     * @param mostThreads the most threads the pool keeps; never fewer than {@link #BASE_THREADS}
     * @param threads     makes the pool's threads
     */
    TimerPool(final int mostThreads, final ThreadFactory threads) {
        super(BASE_THREADS, threads);
        this.mostThreads = Math.max(BASE_THREADS, mostThreads);
    }

    /** A run on one of the pool's threads begins to wait for a lock: a thread more, unless the bound is reached. */
    void runWaits() {
        synchronized (sizing) {
            waiting++;
            resize();
        }
    }

    /** A run that waited goes on or gives up: the thread kept for it, if one was, ends once it is idle. */
    void runGoesOn() {
        synchronized (sizing) {
            waiting--;
            resize();
        }
    }

    /**
     * Sets the most threads the pool keeps, at once: threads past a lower bound end as they fall idle.
     *
     * @param most the bound; never fewer than {@link #BASE_THREADS}
     */
    void boundThreads(final int most) {
        synchronized (sizing) {
            mostThreads = Math.max(BASE_THREADS, most);
            resize();
        }
    }

    /** How many runs wait for a lock on a thread of this pool now. */
    int waitingRuns() {
        synchronized (sizing) {
            return waiting;
        }
    }

    private void resize() {
        final int wanted = Math.min(mostThreads, BASE_THREADS + Math.max(0, waiting));
        if (wanted != getCorePoolSize()) {
            setCorePoolSize(wanted);
        }
    }
}
