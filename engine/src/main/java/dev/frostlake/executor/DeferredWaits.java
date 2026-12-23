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

import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.ScriptedRequest;
import dev.frostlake.transaction.TableLockGate;

import org.antlr.v4.runtime.tree.ParseTree;

/**
 * The waits of a statement that reads rows and changes nothing - a query over a relation, a block's SELECT ... INTO,
 * its LET, assignment or RETURN of an expression that reads one, the query a cursor opens over, a condition that
 * reads a query - slept once the statement has its rows. Sleeping where the call stands, such a statement would keep
 * what its request holds of the engine for as long as it slept, and every session behind it; giving the engine up in
 * the middle would let it read on over tables other sessions wrote meanwhile. So each SYSTEM$WAIT reached while the
 * statement reads answers at once, and the time they add up to is slept when the reading has ended: every row was
 * read before, of one state of each table, and nothing of the reading is read after. Another session lists the
 * statement RUNNING for as long as it sleeps, and a cancel, its timeout or an abort of its session ends it there.
 *
 * <p>The sleep gives up what a {@code CALL SYSTEM$WAIT} standing right after the statement would give up, and takes
 * it back as that would: a request that holds the engine alone, or its data, lets go of it through the release it
 * waits for locks with; a request that runs its statements beside other sessions' holds nothing, as it does while a
 * handler computes between two statements, and each statement to come takes what it needs as it begins; a request
 * that only shares the engine gives up what it shares where the statement is the whole of it, so that nothing of the
 * request - judged to read against the catalog as it stood - runs afterwards over a catalog that may have changed.
 * Anywhere else the time is slept holding what the request holds: on an engine its caller drives directly, and in
 * one statement of a request of several that was judged to read only and to reach no wait.
 *
 * <p>Nothing is gathered inside a statement that goes on over rows it read - a DML or DDL statement, or a query that
 * is part of one: a wait there sleeps where it stands and keeps the engine, since what the statement writes is
 * computed from those rows. A reading that fails does not sleep.
 */
public final class DeferredWaits {

    /** The longest the statement sleeps between two looks at its timeout and cancel. */
    private static final long SLICE_NANOS = 50_000_000L;

    /** How the request running on this thread gives up what it shares of the engine, or nothing. */
    private static final ThreadLocal<EngineLockRelease> OFFERED = new ThreadLocal<EngineLockRelease>();

    /**
     * What the reading running on this thread gathers, where one gathers: the nanoseconds to sleep at its end, and
     * 1 where the reading is the one statement of its request.
     */
    private static final ThreadLocal<long[]> GATHERED = new ThreadLocal<long[]>();

    private DeferredWaits() {
    }

    /**
     * The request running on this thread only shares the engine, and gives what it shares up this way.
     *
     * @param release how it gives the engine up and takes it back
     * @return what a request this one runs inside offered, to hand to {@link #restore}, or null
     */
    public static EngineLockRelease offer(final EngineLockRelease release) {
        final EngineLockRelease displaced = OFFERED.get();
        OFFERED.set(release);
        return displaced;
    }

    /**
     * The request {@link #offer} was called for has ended.
     *
     * @param displaced what {@link #offer} answered
     */
    public static void restore(final EngineLockRelease displaced) {
        if (displaced == null) {
            OFFERED.remove();
        } else {
            OFFERED.set(displaced);
        }
    }

    /**
     * A statement is about to begin on this thread: its waits are gathered where it reads rows and changes nothing,
     * and no statement it runs inside goes on over rows of its own.
     *
     * @param statement the statement, not yet counted among those running
     * @return whether its waits are gathered, to be slept and dropped by {@link #end}
     */
    static boolean begin(final FrostlakeParser.StatementContext statement) {
        if (!StatementsHoldingRows.readsOn(statement)) {
            return false;
        }
        return begin(isWholeRequest(statement));
    }

    /**
     * A reading a block makes outside a statement of its own is about to begin on this thread - a condition's query,
     * a cursor's as it opens: its waits are gathered where no statement running goes on over rows of its own.
     *
     * @return whether its waits are gathered, to be slept and dropped by {@link #end}
     */
    static boolean beginReading() {
        return begin(false);
    }

    private static boolean begin(final boolean whole) {
        if (GATHERED.get() != null || StatementsHoldingRows.any()) {
            return false;
        }
        GATHERED.set(new long[] {0L, whole ? 1L : 0L});
        return true;
    }

    /** Whether a statement about to begin is the outermost of the thread, and its request holds no other. */
    private static boolean isWholeRequest(final FrostlakeParser.StatementContext statement) {
        if (!StatementsHoldingRows.noneRunning()) {
            return false;
        }
        final ParseTree chain = statement.getParent();
        if (!(chain instanceof FrostlakeParser.FlowChainContext)
                || ((FrostlakeParser.FlowChainContext) chain).statement().size() != 1) {
            return false;
        }
        final ParseTree script = chain.getParent();
        return script instanceof FrostlakeParser.SqlScriptContext
            && ((FrostlakeParser.SqlScriptContext) script).flowChain().size() == 1;
    }

    /**
     * A SYSTEM$WAIT reached on this thread is to wait.
     *
     * @param nanos how long
     * @return true where the time was added to what a reading sleeps at its end; false where the call sleeps itself
     */
    static boolean defer(final long nanos) {
        final long[] gathered = GATHERED.get();
        if (gathered == null) {
            return false;
        }
        gathered[0] = Long.MAX_VALUE - gathered[0] < nanos ? Long.MAX_VALUE : gathered[0] + nanos;
        return true;
    }

    /** The reading runs again from its start: what its first run gathered is dropped. */
    static void runsAgain() {
        final long[] gathered = GATHERED.get();
        if (gathered != null) {
            gathered[0] = 0L;
        }
    }

    /**
     * The reading {@link #begin} or {@link #beginReading} answered true for has ended, and the thread holds no row
     * of it: one that has its rows sleeps what its waits gathered, the engine given up meanwhile, and ends as a
     * canceled statement does where a cancel, its timeout or an interrupt comes first.
     *
     * @param completed whether the reading ended with its rows, rather than failed
     */
    static void end(final boolean completed) {
        final long[] gathered = GATHERED.get();
        GATHERED.remove();
        if (completed && gathered != null && gathered[0] > 0L) {
            sleep(gathered[0], gathered[1] != 0L);
        }
    }

    private static void sleep(final long nanos, final boolean whole) {
        final long began = System.nanoTime();
        // A request that runs its statements beside other sessions' stands between two of them: it holds nothing.
        final boolean parked = ScriptedRequest.parkToWait();
        final EngineLockRelease release = parked ? null : releaseOf(whole);
        if (release != null) {
            release.release();
        }
        try {
            long left = nanos;
            while (left > 0L) {
                StatementCancellation.check();
                final long millis = Math.max(1L, Math.min(left, SLICE_NANOS) / 1_000_000L);
                if (release != null) {
                    release.pause(millis);
                } else {
                    Thread.sleep(millis);
                }
                left = nanos - (System.nanoTime() - began);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw StatementCanceledException.canceled();
        } finally {
            if (release != null) {
                release.reacquire();
            }
            if (parked) {
                ScriptedRequest.resume();
            }
        }
        StatementCancellation.check();
    }

    /**
     * How the request running on this thread gives the engine up for a sleep between two of its statements, or null
     * where it keeps what it holds.
     */
    private static EngineLockRelease releaseOf(final boolean whole) {
        final EngineLockRelease held = TableLockGate.givenUpToWait();
        if (held != null) {
            return held;
        }
        // One that only shares the engine was judged against the catalog as it stood: it gives up what it shares
        // only where nothing of it runs afterwards.
        return whole ? OFFERED.get() : null;
    }
}
