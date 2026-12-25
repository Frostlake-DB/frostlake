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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Work a timer repeats. A timer whose run throws fires no more, and nothing tells of it: a round that fails, an
 * {@link Error} such as the heap running out included, is logged here, and the next round comes.
 */
public final class PeriodicJob implements Runnable {

    private static final Logger logger = LoggerFactory.getLogger(PeriodicJob.class);

    private final String name;
    private final Runnable round;

    /**
     * @param name  what the log calls the work
     * @param round one round of it
     */
    public PeriodicJob(final String name, final Runnable round) {
        this.name = name;
        this.round = round;
    }

    @Override
    public void run() {
        try {
            round.run();
        } catch (final Throwable failed) {
            report(failed);
        }
    }

    /** Logging may fail as the round did, on a heap still full; the timer goes on all the same. */
    private void report(final Throwable failed) {
        try {
            logger.error("{} failed; it runs again at its next time", name, failed);
        } catch (final Throwable unreported) {
            return;
        }
    }
}
