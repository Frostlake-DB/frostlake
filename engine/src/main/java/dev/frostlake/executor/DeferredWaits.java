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

import org.antlr.v4.runtime.tree.ParseTree;

/**
 * The waits of a query that only shares the engine with other requests, slept once the query has its rows. Such a
 * query would keep what it shares for as long as it slept, and the first request that asked for the engine alone
 * meanwhile would hold up every session behind it. Giving the engine up in the middle of the query would let it read
 * on over tables other sessions wrote meanwhile; so each SYSTEM$WAIT of the query answers at once, and the time
 * they add up to is slept at the query's end with the engine given up: every row was read before, of one state of
 * each table, and nothing is read after. Another session lists the query RUNNING for as long as it sleeps, and a
 * cancel, its timeout or an abort of its session ends it there.
 *
 * <p>So for the query that is the one statement of a request that only reads: nothing of the request runs after
 * it, over a catalog that may have changed while the engine was given up. A query a block or a procedure runs, and
 * one of a request of several statements, waits where it stands, holding what it shares.
 */
public final class DeferredWaits {

    /** The longest the query sleeps between two looks at its statement's timeout and cancel. */
    private static final long SLICE_NANOS = 50_000_000L;

    /** How the request running on this thread gives up what it shares of the engine, or nothing. */
    private static final ThreadLocal<EngineLockRelease> OFFERED = new ThreadLocal<EngineLockRelease>();

    /** The nanoseconds the query running on this thread is to sleep at its end, where one gathers them. */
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
     * A query begins: its waits are gathered where it is the outermost statement this thread runs and the only one
     * of a request that only shares the engine.
     *
     * @param query the query
     * @return whether its waits are gathered, to be slept by {@link #sleep} and dropped by {@link #end}
     */
    static boolean begin(final FrostlakeParser.QueryStatementContext query) {
        if (OFFERED.get() == null || GATHERED.get() != null || !isWholeRequest(query)) {
            return false;
        }
        GATHERED.set(new long[1]);
        return true;
    }

    /** Whether a query is the outermost statement the thread runs, and its request holds no other. */
    private static boolean isWholeRequest(final FrostlakeParser.QueryStatementContext query) {
        final ParseTree statement = query.getParent();
        if (!(statement instanceof FrostlakeParser.StatementContext)
                || !StatementsHoldingRows.isOutermost((FrostlakeParser.StatementContext) statement)) {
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
     * A SYSTEM$WAIT of the query running on this thread is to wait.
     *
     * @param nanos how long
     * @return true where the time was added to what the query sleeps at its end; false where the call sleeps itself
     */
    static boolean defer(final long nanos) {
        final long[] gathered = GATHERED.get();
        if (gathered == null) {
            return false;
        }
        gathered[0] = Long.MAX_VALUE - gathered[0] < nanos ? Long.MAX_VALUE : gathered[0] + nanos;
        return true;
    }

    /** The query runs again from its start: what its first run gathered is dropped. */
    static void runsAgain() {
        final long[] gathered = GATHERED.get();
        if (gathered != null) {
            gathered[0] = 0L;
        }
    }

    /**
     * The query has its rows: it sleeps what its waits gathered, the engine given up meanwhile, and ends as a
     * canceled statement does where a cancel, its timeout or an interrupt comes first.
     */
    static void sleep() {
        final long[] gathered = GATHERED.get();
        final EngineLockRelease release = OFFERED.get();
        if (gathered == null || release == null || gathered[0] <= 0L) {
            return;
        }
        final long nanos = gathered[0];
        gathered[0] = 0L;
        final long began = System.nanoTime();
        release.release();
        try {
            long left = nanos;
            while (left > 0L) {
                StatementCancellation.check();
                release.pause(Math.max(1L, Math.min(left, SLICE_NANOS) / 1_000_000L));
                left = nanos - (System.nanoTime() - began);
            }
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw StatementCanceledException.canceled();
        } finally {
            release.reacquire();
        }
        StatementCancellation.check();
    }

    /** The query {@link #begin} answered true for has ended. */
    static void end() {
        GATHERED.remove();
    }
}
