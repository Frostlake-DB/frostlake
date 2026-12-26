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
import dev.frostlake.security.SecurityManager;
import dev.frostlake.security.SessionContext;
import dev.frostlake.security.SessionSettings;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What can end a running statement before its answer: its session's STATEMENT_TIMEOUT_IN_SECONDS, a driver's query
 * timeout, a cancel — the driver's {@code Statement.cancel()} or SYSTEM$CANCEL_QUERY — from another thread, and
 * another session's SYSTEM$ABORT_SESSION of its session (see {@link SessionSettings#isAborted()}), and a heap nearly
 * full of what it holds (see {@link HeapGuard}). One is pinned per outermost statement, as the statement's clock is,
 * and the engine's long-running points call {@link #check()}: the operator pipeline between stages, a join's rows,
 * SYSTEM$WAIT, GENERATOR, a block's loops and each statement a block runs. A timeout of zero is the longest, seven
 * days.
 *
 * <p>Setting the flag takes no lock, so a cancel never waits behind the statement it cancels.
 */
public final class StatementCancellation {

    /** The longest a statement may run, which a timeout of zero stands for (live-verified). */
    private static final long LONGEST_SECONDS = 604_800L;

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    /** One less than the calls of {@link #tick()} between two checks, a power of two. */
    private static final int TICK_MASK = 1023;

    /** Each thread's calls of {@link #tick()} so far: a count of its own, which no other thread writes. */
    private static final ThreadLocal<int[]> TICKS = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[1];
        }
    };

    private static final ThreadLocal<StatementCancellation> PINNED = new ThreadLocal<StatementCancellation>();

    /** The token a driver hands the statement it is about to run, taken when the statement is pinned. */
    private static final ThreadLocal<StatementCancellation> OFFERED = new ThreadLocal<StatementCancellation>();

    /** The running statements by query ID, which SYSTEM$CANCEL_QUERY finds them by. */
    private static final Map<String, StatementCancellation> RUNNING = new HashMap<String, StatementCancellation>();

    /**
     * The query IDs the request running on this thread canceled as it was read, before it waited for the engine (see
     * {@link RequestQueryCancels}): its SYSTEM$CANCEL_QUERY of such an ID answers in its turn that it terminated it.
     */
    private static final ThreadLocal<Set<String>> CANCELED_AHEAD = new ThreadLocal<Set<String>>();

    private final int driverSeconds;
    private volatile boolean canceled;
    private volatile long started;
    private volatile long sessionSeconds;
    private volatile String queryId;
    /** The user who runs the statement and the warehouse it runs on, or null while neither is known. */
    private volatile String user;
    private volatile String warehouse;
    /** The settings of the session the statement runs in, or null for a statement of none. */
    private volatile SessionSettings session;
    /** What a {@link HeapGuard} stopped the statement for - see {@link #stopForMemory} - or null. */
    private volatile long[] memoryStop;
    /** How many pieces of work that run to their end are open (see {@link #beginWhole}); the statement's thread's. */
    private volatile int wholes;
    /** The statement this one runs inside of on the same thread, another engine's, or null. */
    private StatementCancellation around;
    /** What a {@link HeapGuard} watches the statement by, or null. */
    private GuardedStatement guarded;

    /**
     * A token for one statement.
     *
     * @param driverSeconds the driver's query timeout in seconds, 0 for none
     */
    public StatementCancellation(final int driverSeconds) {
        this.driverSeconds = driverSeconds;
    }

    /** Cancel the statement this token is pinned to, from any thread; a token not yet pinned starts canceled. */
    public void cancel() {
        canceled = true;
    }

    /** Whether the statement was canceled, rather than out of its time (see {@link #isOver}). */
    public boolean isCanceled() {
        return canceled;
    }

    /**
     * Hand the next statement this thread runs a driver's token; null takes an offer back.
     *
     * @param token the token, or null
     */
    public static void offer(final StatementCancellation token) {
        if (token == null) {
            OFFERED.remove();
        } else {
            OFFERED.set(token);
        }
    }

    /**
     * The token {@link #offer} handed the next statement of this thread.
     *
     * @return the token, or null
     */
    public static StatementCancellation offered() {
        return OFFERED.get();
    }

    /**
     * Refuse the request that comes to its turn on this thread where the token {@link #offer} handed it was
     * canceled while it waited - for its session, its connection or the engine: a statement that has no check on
     * its way, a short INSERT, would otherwise run to its end although it was canceled before it began.
     */
    public static void refuseCanceledBeforeItsTurn() {
        final StatementCancellation offered = OFFERED.get();
        if (offered != null && offered.canceled) {
            throw StatementCanceledException.canceled();
        }
    }

    /**
     * Pin the cancellation of the outermost statement starting on this thread: the driver's offered token, or a fresh
     * one, timed from now by the session's timeout.
     *
     * @param sessionTimeoutSeconds the session's STATEMENT_TIMEOUT_IN_SECONDS, 0 for the longest
     * @param session               the settings of the session the statement runs in, or null
     * @return the token pinned before, to restore with {@link #end}
     */
    static StatementCancellation begin(final long sessionTimeoutSeconds, final SessionSettings session) {
        final StatementCancellation displaced = PINNED.get();
        final StatementCancellation offered = OFFERED.get();
        OFFERED.remove();
        final StatementCancellation token = offered != null ? offered : new StatementCancellation(0);
        token.started = System.nanoTime();
        token.sessionSeconds = sessionTimeoutSeconds > 0 ? sessionTimeoutSeconds : LONGEST_SECONDS;
        token.session = session;
        token.around = displaced;
        PINNED.set(token);
        return displaced;
    }

    /**
     * Has the statement just pinned watched as the heap fills (see {@link HeapGuard}).
     *
     * @param config the engine's configuration
     */
    static void guard(final EngineConfig config) {
        final StatementCancellation token = PINNED.get();
        token.guarded = HeapGuard.began(token, config, token.session);
    }

    /**
     * Begins a piece of work of the pinned statement that a nearly full heap does not stop half-way, a commit; it ends
     * with {@link #endWhole}.
     *
     * @return the statement, or null when none is pinned
     */
    public static StatementCancellation beginWhole() {
        final StatementCancellation token = PINNED.get();
        if (token != null) {
            token.wholes = token.wholes + 1;
        }
        return token;
    }

    /**
     * Ends what {@link #beginWhole} began.
     *
     * @param token what it answered
     */
    public static void endWhole(final StatementCancellation token) {
        if (token != null) {
            token.wholes = token.wholes - 1;
        }
    }

    /** Whether the heap's guard may stop the statement now: it is not stopped yet, nor in work that runs to its end. */
    boolean mayStopForMemory() {
        return memoryStop == null && !canceled && wholes == 0;
    }

    /**
     * Stops the statement for the memory it holds, from any thread. The sentence it is refused with is put together
     * as it ends: a heap this full may have no room for it now.
     *
     * @param percent how many percent of the heap are in use
     * @param maxMb   the megabytes the heap may hold
     * @param heldMb  about how many of them the statement holds
     */
    void stopForMemory(final long percent, final long maxMb, final long heldMb) {
        memoryStop = new long[] {percent, maxMb, heldMb};
    }

    /** Whether the heap's guard stopped the statement. */
    boolean isStoppedForMemory() {
        return memoryStop != null;
    }

    /** The query ID the statement runs under, or null. */
    String ownQueryId() {
        return queryId;
    }

    /** What the statement, or one it runs inside of, was stopped with for its memory, where it may end now. */
    private long[] memoryStop() {
        for (StatementCancellation token = this; token != null; token = token.around) {
            if (token.memoryStop != null && wholes == 0) {
                return token.memoryStop;
            }
        }
        return null;
    }

    /**
     * Unpin the statement's token and put back what {@link #begin} displaced.
     *
     * @param displaced the token pinned before
     */
    static void end(final StatementCancellation displaced) {
        final StatementCancellation token = PINNED.get();
        if (token != null) {
            HeapGuard.ended(token.guarded);
            token.guarded = null;
        }
        if (token != null && token.queryId != null) {
            synchronized (RUNNING) {
                RUNNING.remove(token.queryId);
            }
        }
        if (displaced == null) {
            PINNED.remove();
        } else {
            PINNED.set(displaced);
        }
    }

    /**
     * Record the query ID the pinned statement runs under, so SYSTEM$CANCEL_QUERY can find it.
     *
     * @param id        the query ID
     * @param user      the user who runs it
     * @param warehouse the warehouse it runs on, or null
     */
    static void runningAs(final String id, final String user, final String warehouse) {
        final StatementCancellation token = PINNED.get();
        if (token == null || id == null) {
            return;
        }
        token.queryId = id;
        token.user = user;
        token.warehouse = warehouse;
        synchronized (RUNNING) {
            RUNNING.put(id, token);
        }
    }

    /**
     * Run a child statement of the pinned statement — one of a block's, a procedure's or an EXECUTE IMMEDIATE's text —
     * under its own query ID until {@link #childEnded}: what it writes is named by that ID, and SYSTEM$CANCEL_QUERY
     * finds the statement by it too.
     *
     * @param id the child statement's query ID
     * @return the ID the pinned statement ran under before, to put back with {@link #childEnded}
     */
    static String childRunningAs(final String id) {
        final StatementCancellation token = PINNED.get();
        if (token == null || id == null) {
            return null;
        }
        final String before = token.queryId;
        token.queryId = id;
        synchronized (RUNNING) {
            RUNNING.put(id, token);
        }
        return before;
    }

    /**
     * The child statement {@link #childRunningAs} began has ended: the pinned statement runs under the ID it ran
     * under before.
     *
     * @param id     the child statement's query ID
     * @param before what {@link #childRunningAs} answered
     */
    static void childEnded(final String id, final String before) {
        final StatementCancellation token = PINNED.get();
        if (token == null || id == null) {
            return;
        }
        synchronized (RUNNING) {
            RUNNING.remove(id);
        }
        token.queryId = before;
    }

    /**
     * The query ID the pinned statement runs under: the innermost statement this thread runs that is recorded
     * under an ID of its own, a procedure's statement rather than its CALL.
     *
     * @return the ID, or null when no statement is pinned or it has none yet
     */
    public static String runningQueryId() {
        final StatementCancellation token = PINNED.get();
        return token == null ? null : token.queryId;
    }

    /**
     * Cancel the running statement a query ID names.
     *
     * @param id       the query ID
     * @param security what decides whether the caller may cancel it, or null for an engine without checks
     * @return whether one the caller may cancel was running under it
     */
    static boolean cancelRunning(final String id, final SecurityManager security) {
        final Set<String> ahead = CANCELED_AHEAD.get();
        if (ahead != null && ahead.remove(id)) {
            // Canceled as the request was read; it may have ended since, which is what the cancel did.
            cancelNow(id, security);
            return true;
        }
        return cancelNow(id, security);
    }

    /**
     * Cancel the running statement a query ID names, as the request running on this thread is read, before it waits
     * for the engine: the request's SYSTEM$CANCEL_QUERY of that ID answers in its turn that it terminated it, once the
     * statement may have ended.
     *
     * @param id       the query ID
     * @param security what decides whether the caller may cancel it
     */
    static void cancelAhead(final String id, final SecurityManager security) {
        if (!cancelNow(id, security)) {
            return;
        }
        Set<String> ahead = CANCELED_AHEAD.get();
        if (ahead == null) {
            ahead = new HashSet<String>();
            CANCELED_AHEAD.set(ahead);
        }
        ahead.add(id);
    }

    /**
     * Begin reading a request on this thread: no query ID is canceled ahead for it yet.
     *
     * @return what an enclosing request canceled ahead, to put back with {@link #endCanceledAhead}
     */
    static Set<String> beginCanceledAhead() {
        final Set<String> displaced = CANCELED_AHEAD.get();
        CANCELED_AHEAD.remove();
        return displaced;
    }

    /**
     * The request {@link #beginCanceledAhead} began on this thread has ended.
     *
     * @param displaced what {@link #beginCanceledAhead} answered
     */
    static void endCanceledAhead(final Set<String> displaced) {
        if (displaced == null) {
            CANCELED_AHEAD.remove();
        } else {
            CANCELED_AHEAD.set(displaced);
        }
    }

    /**
     * Cancel for a session what a query ID names, from any thread and without waiting for anything: the statement
     * running under it, or - where none runs under it - the request a client submitted under it that has not come
     * to run. Whether the session may is judged as the session, with its user and its roles, as its
     * SYSTEM$CANCEL_QUERY of that ID is judged.
     *
     * @param id          the query ID
     * @param submitted   the token of the request submitted under that ID and not answered yet, or null for none
     * @param submittedBy the user who submitted it
     * @param security    what decides whether the session may cancel it
     * @param session     the settings of the session that cancels
     * @return whether a statement or a request the session may cancel was there to cancel
     */
    public static boolean cancelFor(final String id, final StatementCancellation submitted, final String submittedBy,
                                    final SecurityManager security, final SessionSettings session) {
        final SessionContext context = security.getSessionContext();
        final SessionSettings bound = context.getBoundSettings();
        context.bindSettings(session);
        try {
            if (cancelNow(id, security)) {
                return true;
            }
            if (submitted == null || !security.mayCancelQuery(submittedBy, null)) {
                return false;
            }
            submitted.cancel();
            return true;
        } finally {
            if (bound == null) {
                context.unbindSettings();
            } else {
                context.bindSettings(bound);
            }
        }
    }

    /** Cancel the running statement a query ID names; whether one the caller may cancel was running under it. */
    private static boolean cancelNow(final String id, final SecurityManager security) {
        final StatementCancellation token;
        synchronized (RUNNING) {
            token = RUNNING.get(id);
        }
        if (token == null || security != null && !security.mayCancelQuery(token.user, token.warehouse)) {
            return false;
        }
        token.cancel();
        return true;
    }

    /**
     * The token pinned to the statement this thread runs: what a watch on a guest language's execution reads from
     * another thread (see GuestWatch).
     *
     * @return the token, or null when no statement is pinned
     */
    public static StatementCancellation pinned() {
        return PINNED.get();
    }

    /**
     * Whether the statement this token is pinned to is over: canceled, its session aborted, or its time up, as
     * {@link #check()} judges it. Read from any thread.
     *
     * @return whether it is over
     */
    public boolean isOver() {
        if (canceled || session != null && session.isAborted() || memoryStop() != null) {
            return true;
        }
        final long elapsed = System.nanoTime() - started;
        return driverSeconds > 0 && elapsed >= driverSeconds * NANOS_PER_SECOND
            || elapsed >= sessionSeconds * NANOS_PER_SECOND;
    }

    /**
     * {@link #check()} once in every thousand or so calls: what a loop over rows calls for each, at the cost of a
     * count. Each thread counts its own calls, so the row loops of statements that run beside each other write
     * nothing in common, and a statement is checked after that many rows of its own however many others run. While a
     * statement stopped for its memory is still to end every call checks: a thousand rows may hold what is left.
     */
    public static void tick() {
        final int[] ticks = TICKS.get();
        if ((++ticks[0] & TICK_MASK) == 0 || HeapGuard.isStopping()) {
            check();
        }
    }

    /**
     * End the pinned statement here if it was canceled, its session was aborted or its time is up; nothing when none
     * is pinned.
     */
    public static void check() {
        final StatementCancellation token = PINNED.get();
        if (token == null) {
            return;
        }
        if (token.canceled || token.session != null && token.session.isAborted()) {
            throw StatementCanceledException.canceled();
        }
        final long[] memoryStop = token.memoryStop();
        if (memoryStop != null) {
            throw StatementCanceledException.stoppedForMemory(memoryStop[0], memoryStop[1], memoryStop[2]);
        }
        final long elapsed = System.nanoTime() - token.started;
        if (token.driverSeconds > 0 && elapsed >= token.driverSeconds * NANOS_PER_SECOND) {
            // A driver's query timeout is the driver canceling the statement (live-verified).
            throw StatementCanceledException.canceled();
        }
        if (elapsed >= token.sessionSeconds * NANOS_PER_SECOND) {
            throw StatementCanceledException.timedOut(token.sessionSeconds);
        }
    }
}
