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
package dev.frostlake.executor;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.security.SessionSettings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The safety net under a heap that is nearly full: the statement that holds the most is stopped, with a refusal that
 * says why, and the sessions beside it go on, where each thread that asked for memory next would have failed. One
 * guards the JVM, however many engines run in it: a daemon thread, there while statements run, that asks a few times a
 * second whether the garbage collector ran and adds up what the running statements allocated.
 *
 * <p><b>Nearly full</b> is what a collection of the whole heap left in it, so garbage is never taken for data: a full
 * heap that a collection empties stops no statement. A collection of the whole heap is itself what the JVM does only
 * once it has no room left.
 *
 * <p><b>Which statement</b> is judged by the heap's growth. What a collection left more than the one before it is laid
 * to the statements that allocated meanwhile, each by what it allocated and by how much of what it allocated earlier
 * stayed; so a long query that allocates a great deal and keeps nothing is not taken for the one that fills the heap.
 * A statement that holds less than a twentieth of the heap is never stopped: where the tables fill the heap, stopping
 * statements frees nothing, and they run on as they would without a guard.
 *
 * <p>One is stopped at a time, by its {@link StatementCancellation}, so it ends and is undone as a canceled statement
 * is; the next is looked for once a collection that began after its end finds the heap full still.
 */
public final class HeapGuard {

    private static final Logger logger = LoggerFactory.getLogger(HeapGuard.class);

    private static final long BYTES_PER_MB = 1024L * 1024L;
    /** A statement is stopped only for at least one part in this many of the heap. */
    private static final long LEAST_PART = 20;
    /** What a statement must have allocated, one part in this many of the heap, before what stayed of it is telling. */
    private static final long TELLING_PART = 100;
    /** How long a stopped statement may take to end before another is looked for. */
    private static final long ENDS_WITHIN_MILLIS = 10_000;

    /** How long the thread that looks at the heap sleeps between two looks. */
    private static final long LOOK_MILLIS = 50;
    /** How long it stays once no statement runs. */
    private static final long IDLE_NANOS = 30_000_000_000L;

    /** No thread's id. */
    private static final long NONE = -1;

    private static volatile HeapGuard guard = new HeapGuard(new JvmHeapSource());

    /** Whether a statement that was stopped is still to end; its thread then looks at every row (see tick()). */
    private static volatile boolean stopping;

    private final HeapSource source;
    private final Set<GuardedStatement> running = ConcurrentHashMap.newKeySet();
    /** Whether the source tells of collections: asked as the first statement comes. */
    private volatile Boolean tells;
    /** The thread that looks at the heap while statements run, or null once none has for a while. */
    private volatile Thread watcher;
    /** What the last collection left in the heap. */
    private volatile long lastUsedBytes;

    /** What the heap grew by that is laid to no running statement: those that ended left it, as data or as garbage. */
    private long looseBytes;

    /** The thread of the statement stopped last until that has ended; when it was stopped, and when the last ended. */
    private volatile long stoppedThread = NONE;
    private long stoppedAtMillis;
    private long endedAtMillis = -1;

    HeapGuard(final HeapSource source) {
        this.source = source;
    }

    /**
     * Puts another guard in place of the JVM's, for a test that says itself what the heap holds.
     *
     * @param other the guard
     * @return the one it displaced, to be put back
     */
    static HeapGuard use(final HeapGuard other) {
        final HeapGuard displaced = guard;
        guard = other;
        stopping = false;
        return displaced;
    }

    /** Whether a statement was stopped and has not ended yet. */
    static boolean isStopping() {
        return stopping;
    }

    /**
     * Watches the outermost statement starting on this thread, if its engine wants it to.
     *
     * @param token   what the statement is stopped by
     * @param config  its engine's configuration, or null
     * @param session its session's settings, or null
     * @return the statement, for {@link #ended}, or null where it is not watched
     */
    static GuardedStatement began(final StatementCancellation token, final EngineConfig config,
                                  final SessionSettings session) {
        if (config == null || !config.isMemoryGuardEnabled()) {
            return null;
        }
        return guard.watch(token, config.getMemoryGuardPercent(), session == null ? -1 : session.getSessionNumber(),
            Thread.currentThread().getId());
    }

    /** The statement {@link #began} answered has its answer or its failure. */
    static void ended(final GuardedStatement statement) {
        if (statement != null) {
            guard.leave(statement);
            if (stopping && statement.token().isStoppedForMemory()) {
                stopping = false;
            }
        }
    }

    /** The outermost statement of this thread is over, undone where it failed, and holds nothing any more. */
    public static void letGo() {
        final HeapGuard current = guard;
        if (current.stoppedThread == Thread.currentThread().getId()) {
            current.over();
        }
    }

    /** Watches a statement a thread is starting; null where this JVM does not tell of its heap. */
    GuardedStatement watch(final StatementCancellation token, final int percent, final long sessionNumber,
                           final long thread) {
        if (tells == null) {
            ask();
        }
        if (!tells.booleanValue()) {
            return null;
        }
        final GuardedStatement statement = new GuardedStatement(token, sessionNumber, thread, percent,
            source.allocatedBytes(thread), lastUsedBytes);
        running.add(statement);
        if (watcher == null) {
            startWatcher();
        }
        return statement;
    }

    private synchronized void ask() {
        if (tells != null) {
            return;
        }
        boolean answered;
        try {
            answered = source.tells();
            lastUsedBytes = source.usedBytes();
        } catch (final RuntimeException | LinkageError none) {
            // A JVM without these beans runs without a guard.
            logger.debug("No statement is stopped as the heap fills: {}", none.toString());
            answered = false;
        }
        tells = Boolean.valueOf(answered);
    }

    private synchronized void startWatcher() {
        if (watcher != null) {
            return;
        }
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                watchHeap();
            }
        }, "frostlake-heap-guard");
        thread.setDaemon(true);
        // Nothing of the application the first statement came from is kept by it.
        thread.setContextClassLoader(null);
        watcher = thread;
        try {
            thread.start();
        } catch (final OutOfMemoryError noThread) {
            // The statement runs without it, and the next one asks for it again.
            watcher = null;
        }
    }

    private void watchHeap() {
        long idleSince = System.nanoTime();
        while (true) {
            try {
                Thread.sleep(LOOK_MILLIS);
                source.look(this);
            } catch (final InterruptedException ended) {
                watcher = null;
                return;
            } catch (final RuntimeException | Error missed) {
                // The heap has no room for the look itself: the next one comes after the next collection.
                continue;
            }
            if (!running.isEmpty()) {
                idleSince = System.nanoTime();
            } else if (System.nanoTime() - idleSince > IDLE_NANOS) {
                watcher = null;
                if (running.isEmpty()) {
                    return;
                }
                // One came as the thread was about to end, and may have seen it still.
                synchronized (this) {
                    if (watcher != null) {
                        return;
                    }
                    watcher = Thread.currentThread();
                }
            }
        }
    }

    private synchronized void over() {
        stoppedThread = NONE;
        stopping = false;
        endedAtMillis = source.nowMillis();
    }

    /**
     * A garbage collection has ended.
     *
     * @param reading what it left
     */
    synchronized void collected(final HeapReading reading) {
        account(reading);
        if (!reading.isLiveOnly()) {
            return;
        }
        if (stoppedThread != NONE) {
            if (source.nowMillis() - stoppedAtMillis < ENDS_WITHIN_MILLIS) {
                return;
            }
            stoppedThread = NONE;
        }
        if (reading.beganMillis() <= endedAtMillis) {
            return;
        }
        final GuardedStatement most = holdingMost(reading);
        if (most != null) {
            stop(most, reading);
        }
    }

    private void leave(final GuardedStatement statement) {
        running.remove(statement);
        if (statement.heldBytes() > 0) {
            synchronized (this) {
                looseBytes += statement.heldBytes();
            }
        }
    }

    /** Lays what the heap grew by since the last collection to the statements that allocated meanwhile. */
    private void account(final HeapReading reading) {
        final long grown = reading.usedBytes() - lastUsedBytes;
        lastUsedBytes = reading.usedBytes();
        final GuardedStatement[] statements = running.toArray(new GuardedStatement[0]);
        final long[] allocated = new long[statements.length];
        final double[] weights = new double[statements.length];
        double weighed = 0;
        long held = 0;
        for (int i = 0; i < statements.length; i++) {
            allocated[i] = statements[i].allocatedSince(source.allocatedBytes(statements[i].threadId()));
            weights[i] = allocated[i] * statements[i].keeps(reading.maxBytes() / TELLING_PART);
            weighed += weights[i];
            held += statements[i].heldBytes();
        }
        long laid = 0;
        for (int i = 0; i < statements.length; i++) {
            laid += statements[i].grew(allocated[i],
                grown <= 0 || weighed <= 0 ? 0 : (long) (grown * (weights[i] / weighed)));
        }
        if (grown >= 0) {
            looseBytes += grown - laid;
        } else {
            // What the statements that ended left goes first; the rest is what the running ones let go.
            final long loose = Math.min(looseBytes, -grown);
            looseBytes -= loose;
            final long gone = Math.min(held, -grown - loose);
            for (int i = 0; i < statements.length && gone > 0; i++) {
                statements[i].shrank((held - gone) / (double) held);
            }
        }
        for (final GuardedStatement statement : statements) {
            statement.left(reading.usedBytes());
        }
    }

    private GuardedStatement holdingMost(final HeapReading reading) {
        GuardedStatement most = null;
        for (final GuardedStatement statement : running) {
            if (reading.usedBytes() >= reading.maxBytes() / 100 * statement.percent()
                    && statement.heldBytes() >= reading.maxBytes() / LEAST_PART
                    && statement.token().mayStopForMemory()
                    && (most == null || statement.heldBytes() > most.heldBytes())) {
                most = statement;
            }
        }
        return most;
    }

    private void stop(final GuardedStatement statement, final HeapReading reading) {
        final long percent = reading.usedBytes() / Math.max(1, reading.maxBytes() / 100);
        final long maxMb = reading.maxBytes() / BYTES_PER_MB;
        final long heldMb = statement.heldBytes() / BYTES_PER_MB;
        stoppedThread = statement.threadId();
        stoppedAtMillis = source.nowMillis();
        statement.token().stopForMemory(percent, maxMb, heldMb);
        stopping = true;
        if (!running.contains(statement)) {
            // It ended by itself meanwhile, and nothing would tell that it has.
            over();
            return;
        }
        logger.warn("Stopping statement {} of session {}: {}% of the heap's {} MB is in use after a full garbage"
            + " collection, and the statement holds about {} MB of it", statement.token().ownQueryId(),
            statement.sessionNumber() < 0 ? "none" : String.valueOf(statement.sessionNumber()), percent, maxMb,
            heldMb);
    }
}
