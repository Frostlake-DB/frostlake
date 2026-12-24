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
package dev.frostlake.features;

import dev.frostlake.executor.DynamicTableBesideListener;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Follows the refreshes that compute with the engine let go, and runs work of a test's while one of them computes:
 * the work runs on a thread of its own - the refreshing thread holds nothing of the engine, but is in the middle of
 * its statement - and the refresh goes on computing once the work has ended, or once another refresh has come to
 * wait for this one.
 */
public final class RefreshBesideWatch implements DynamicTableBesideListener {

    private static final long PATIENCE_MINUTES = 2L;

    private final List<String> events = Collections.synchronizedList(new ArrayList<String>());
    private final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
    private volatile String during;
    private volatile Runnable work;
    private volatile Thread worker;
    private volatile CountDownLatch goOn = new CountDownLatch(0);

    /**
     * Runs work while the next refresh of a table computes.
     *
     * @param table the table's name as the catalog holds it
     * @param then  the work
     */
    public void during(final String table, final Runnable then) {
        during = table;
        work = then;
    }

    /** What was told so far, each as {@code computing T}, {@code waiting T}, {@code published T}, {@code discarded T: why}. */
    public List<String> events() {
        synchronized (events) {
            return new ArrayList<String>(events);
        }
    }

    /** Forgets what was told so far. */
    public void clear() {
        events.clear();
    }

    /**
     * Waits for the work started while a refresh computed, and fails the test where it failed or did not end.
     *
     * @throws InterruptedException when the calling thread is interrupted
     */
    public void finish() throws InterruptedException {
        final Thread started = worker;
        if (started != null) {
            started.join(TimeUnit.MINUTES.toMillis(PATIENCE_MINUTES));
            if (started.isAlive()) {
                throw new AssertionError("the work started while a refresh computed did not end");
            }
            worker = null;
        }
        final Throwable failed = failure.get();
        if (failed != null) {
            throw new AssertionError("the work started while a refresh computed failed", failed);
        }
        if (work != null) {
            throw new AssertionError("no refresh of " + during + " computed with the engine let go");
        }
    }

    @Override
    public void computing(final String database, final String schema, final String table) {
        events.add("computing " + table);
        final Runnable then = work;
        if (then == null || !table.equals(during)) {
            return;
        }
        work = null;
        final CountDownLatch ended = new CountDownLatch(1);
        goOn = ended;
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    then.run();
                } catch (final Throwable failed) {
                    failure.compareAndSet(null, failed);
                } finally {
                    ended.countDown();
                }
            }
        }, "while-" + table + "-computes");
        worker = thread;
        thread.start();
        try {
            if (!ended.await(PATIENCE_MINUTES, TimeUnit.MINUTES)) {
                failure.compareAndSet(null, new AssertionError("the work did not end while " + table + " computed"));
            }
        } catch (final InterruptedException interruption) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void waiting(final String database, final String schema, final String table) {
        events.add("waiting " + table);
        // The refresh that waits is the work's own, or the work waits for it: the computation goes on.
        goOn.countDown();
    }

    @Override
    public void published(final String database, final String schema, final String table) {
        events.add("published " + table);
    }

    @Override
    public void discarded(final String database, final String schema, final String table, final String why) {
        events.add("discarded " + table + ": " + why);
    }
}
