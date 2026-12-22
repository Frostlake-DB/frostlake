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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * The waits of the tests that run several threads. Each ends: a thread still running after a time no healthy run
 * comes near fails the test, naming the thread and where it stands, so a deadlock is a failed test and not a build
 * that hangs.
 */
public final class BoundedWait {

    /** Far beyond any wait of a run that works, on a loaded machine too. */
    private static final long LIMIT_SECONDS = 300;

    private BoundedWait() {
    }

    /**
     * Waits for a thread to end.
     *
     * @param thread the thread, started
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public static void join(final Thread thread) throws InterruptedException {
        join(thread, TimeUnit.SECONDS.toMillis(LIMIT_SECONDS));
    }

    /**
     * Waits for a thread to end, for as long as given.
     *
     * @param thread the thread, started
     * @param limitMillis the longest wait
     * @throws InterruptedException when the waiting thread is interrupted
     */
    static void join(final Thread thread, final long limitMillis) throws InterruptedException {
        thread.join(limitMillis);
        if (!thread.isAlive()) {
            return;
        }
        final StringBuilder where = new StringBuilder();
        for (final StackTraceElement frame : thread.getStackTrace()) {
            where.append("\n    at ").append(frame);
        }
        // Stopped if it can be, so that it holds nothing the next test waits for.
        thread.interrupt();
        fail("The thread \"" + thread.getName() + "\" has not ended within " + limitMillis + " ms. It stands" + where);
    }

    /**
     * Waits for a latch to open.
     *
     * @param latch the latch
     * @throws InterruptedException when the waiting thread is interrupted
     */
    public static void await(final CountDownLatch latch) throws InterruptedException {
        await(latch, TimeUnit.SECONDS.toMillis(LIMIT_SECONDS));
    }

    /**
     * Waits for a latch to open, for as long as given.
     *
     * @param latch the latch
     * @param limitMillis the longest wait
     * @throws InterruptedException when the waiting thread is interrupted
     */
    static void await(final CountDownLatch latch, final long limitMillis) throws InterruptedException {
        if (!latch.await(limitMillis, TimeUnit.MILLISECONDS)) {
            fail("The latch still waits for " + latch.getCount() + " call(s) after " + limitMillis + " ms");
        }
    }
}
