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
 * A thread of a test that sets an interleaving up itself: it comes for something of the engine, says so once it
 * holds it, and keeps it until the test tells it to let go. Every wait ends: a holder that never comes to hold, or
 * never ends, fails the test saying which.
 */
abstract class ScriptedHolder implements Runnable {

    /** Far beyond any wait of a run that works, on a loaded machine too. */
    private static final long LIMIT_SECONDS = 300;

    private final CountDownLatch holding = new CountDownLatch(1);
    private final CountDownLatch letGo = new CountDownLatch(1);
    private final Thread thread;
    private volatile Throwable failure;

    ScriptedHolder(final String name) {
        thread = new Thread(this, name);
        thread.setDaemon(true);
    }

    /** Takes what the holder comes for, calls {@link #held} holding it, and lets it go. */
    protected abstract void come();

    @Override
    public final void run() {
        try {
            come();
        } catch (final RuntimeException | Error failed) {
            failure = failed;
        }
    }

    /** Says that the holder holds what it came for, and waits to be told to let go. */
    protected final void held() {
        holding.countDown();
        try {
            if (!letGo.await(LIMIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException(thread.getName() + " was never told to let go");
            }
        } catch (final InterruptedException interruption) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(thread.getName() + " was interrupted", interruption);
        }
    }

    /**
     * Starts the holder.
     *
     * @return this
     */
    ScriptedHolder start() {
        thread.start();
        return this;
    }

    /**
     * The holder's thread.
     *
     * @return the thread
     */
    Thread thread() {
        return thread;
    }

    /**
     * Whether the holder holds what it came for.
     *
     * @return true from {@link #held} on
     */
    boolean holds() {
        return holding.getCount() == 0;
    }

    /** Waits until the holder holds what it came for, or fails saying it never did. */
    void awaitHolding() throws InterruptedException {
        if (!holding.await(LIMIT_SECONDS, TimeUnit.SECONDS)) {
            fail(thread.getName() + " never came to hold what it came for");
        }
        failed();
    }

    /** Tells the holder to let go, without waiting for it: for a test that ends, however it went. */
    void letGo() {
        letGo.countDown();
    }

    /** Tells the holder to let go, and waits until it has ended. */
    void end() throws InterruptedException {
        letGo.countDown();
        thread.join(TimeUnit.SECONDS.toMillis(LIMIT_SECONDS));
        if (thread.isAlive()) {
            fail(thread.getName() + " never ended");
        }
        failed();
    }

    private void failed() {
        if (failure != null) {
            fail(thread.getName() + " failed: " + failure, failure);
        }
    }
}
