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
package dev.frostlake.storage;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The order the time-travel snapshots were taken in, across every table: each snapshot draws the next number. A
 * point that is a STATEMENT reads by this order rather than by the clock, which two statements inside one
 * millisecond share.
 */
public final class SnapshotSequence {

    private static final AtomicLong LAST = new AtomicLong();

    /** The number of the commit this thread applies, or null outside one. */
    private static final ThreadLocal<Long> COMMIT = new ThreadLocal<Long>();

    private SnapshotSequence() {
    }

    /** The next number, for a snapshot being taken. */
    static long next() {
        return LAST.incrementAndGet();
    }

    /**
     * Makes every number drawn from now on follow {@code sequence}: a history a snapshot of an engine's state carried
     * keeps its order among what is taken after it, whichever process drew its numbers.
     *
     * @param sequence a number a restored snapshot drew
     */
    public static void advancePast(final long sequence) {
        while (true) {
            final long last = LAST.get();
            if (last >= sequence || LAST.compareAndSet(last, sequence)) {
                return;
            }
        }
    }

    /**
     * The number the latest snapshot drew: every snapshot taken so far is at or below it.
     *
     * @return the latest number drawn
     */
    public static long current() {
        return LAST.get();
    }

    /**
     * Draws one number for all the changes of the commit this thread is about to apply, which holds the rows and the
     * streams it changes: a transaction that begins meanwhile comes before every change of it or after every one.
     *
     * @return the number
     */
    public static long beginCommit() {
        final long number = next();
        COMMIT.set(Long.valueOf(number));
        return number;
    }

    /** The commit {@link #beginCommit} numbered is applied. */
    public static void endCommit() {
        COMMIT.remove();
    }

    /**
     * The number a change captured now takes: its commit's, or outside one the latest drawn.
     *
     * @return the number
     */
    public static long ofChange() {
        final Long commit = COMMIT.get();
        return commit == null ? current() : commit.longValue();
    }

    /**
     * Draw the next number for a moment that is no snapshot — a stream's offset — so it falls strictly between the
     * snapshots taken before and after it.
     *
     * @return the number
     */
    public static long mark() {
        return next();
    }
}
