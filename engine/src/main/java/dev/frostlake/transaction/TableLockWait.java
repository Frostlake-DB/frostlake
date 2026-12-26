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

package dev.frostlake.transaction;

import dev.frostlake.metastore.model.Stream;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * A statement that met a table or a stream another session's open transaction holds (see {@link TableLockGate}),
 * raised before the statement writes anything. The statement's dispatch waits for the holder and runs the statement
 * again; when waiting is not allowed or lasts past the session's LOCK_TIMEOUT the statement is refused in the
 * account's words (live-verified), and a transaction it runs in stays open.
 *
 * <p>A wait that closes a cycle - the holder waits, directly or through other transactions, for the waiter - is a
 * deadlock. Its most recent waiting statement is refused once it has waited the engine's deadlock detection time, the
 * other waits going on, and its transaction stays open (live-verified: about five minutes; a LOCK_TIMEOUT shorter than
 * that refuses every waiter of the cycle first).
 *
 * <p>Work that runs inside a statement as a session of its own, a task's run inside EXECUTE TASK, sets that
 * statement's transaction aside until it ends. The transaction waits for whatever the work waits for, and work that
 * meets a lock of that very transaction is refused at once: nothing could ever let the lock go. So is a statement of a
 * transaction a procedure began beside its caller's that meets a lock of the caller's.
 */
public final class TableLockWait extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** How often a waiting statement looks whether the holder is still open. */
    private static final long POLL_MILLIS = 20L;

    private final transient Transaction holder;
    private final String fullyQualifiedName;
    private final String tableName;
    /** The stream whose lock the statement met, or null for a table's. */
    private final transient Stream stream;

    TableLockWait(final Transaction holder, final String fullyQualifiedName, final String tableName) {
        this(holder, fullyQualifiedName, tableName, null);
    }

    private TableLockWait(final Transaction holder, final String resource, final String name, final Stream stream) {
        super((stream != null ? "stream " : "table ") + name + " is locked by transaction " + holder.getPublicId(),
            null, false, false);
        this.holder = holder;
        this.fullyQualifiedName = resource;
        this.tableName = name;
        this.stream = stream;
    }

    /**
     * A statement that met a stream another session's open transaction holds (see
     * {@link TableLockGate#requireStreamFree}).
     *
     * @param holder   the transaction that holds the stream
     * @param stream   the stream
     * @param resource its full name
     * @param name     its name as the refusal names it
     * @return the wait
     */
    static TableLockWait onStream(final Transaction holder, final Stream stream, final String resource,
                                  final String name) {
        return new TableLockWait(holder, resource, name, stream);
    }

    /**
     * Waits for the holder to commit or roll back, the engine's lock given up meanwhile. The wait ends early, with the
     * statement, when its timeout passes, it is canceled, its session is aborted or the engine shuts down.
     *
     * @param transactions   the engine's transactions
     * @param timeoutSeconds the session's LOCK_TIMEOUT
     * @param waitingSince   when this wait began ({@link System#nanoTime()}): each lock a statement meets is waited for
     *                       LOCK_TIMEOUT seconds on its own, as the parameter's description says
     * @param deadlockSeconds how long a wait that closes a deadlock lasts before the statement is refused
     * @param stop           what ends the statement before the holder does
     */
    public void await(final TransactionManager transactions, final long timeoutSeconds, final long waitingSince,
                      final long deadlockSeconds, final LockWaitStop stop) {
        // The refusal names the waiting statement by the ID it runs under.
        final String running = stop.waitingQueryId();
        final String waitingQueryId = running != null ? running : UUID.randomUUID().toString();
        if (timeoutSeconds <= 0) {
            throw refusal("is currently not allowed.", waitingQueryId);
        }
        final List<Transaction> aside = transactions.setAsideHere();
        if (aside.contains(holder) || enclosesOwn(transactions.getCurrentTransaction())) {
            throw deadlock(waitingQueryId);
        }
        if (TableLockGate.release() == null || TableLockGate.sharesOnly()) {
            // Sent for a statement another thread runs and holds the engine for (see TableLockGate#refuseHeld), or
            // by one that only shares the engine where it stands: waiting, it would give nothing up and keep out
            // the request that ends the holder until the timeout.
            throw refusal("is currently not allowed.", waitingQueryId);
        }
        // Counted as time passed since the wait began, never as a point of the clock: a timeout longer than the clock
        // counts - the conversion stops at its largest value - is one that never passes.
        final long timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds);
        // The waiting statement's lock shows as WAITING in SHOW LOCKS for as long as it waits.
        final Transaction waiter = transactions.getCurrentTransaction();
        final long began = System.nanoTime();
        if (waiter != null) {
            waiter.beginWaiting(fullyQualifiedName, waitingQueryId, stream != null);
            waiter.waitOn(holder, began);
        }
        // The transactions that go on only once the waiter's work has ended wait as it does: those set aside for
        // it, and the enclosing scopes' ones a procedure's or a block's own transaction was begun beside.
        final List<Transaction> waitingWith = new ArrayList<Transaction>(aside);
        for (Transaction outer = waiter == null ? null : waiter.getOuter(); outer != null;
                outer = outer.getOuter()) {
            waitingWith.add(outer);
        }
        for (final Transaction outer : waitingWith) {
            outer.waitOn(holder, began);
        }
        final long deadlockNanos = TimeUnit.SECONDS.toNanos(Math.max(0L, deadlockSeconds));
        final EngineLockRelease release = TableLockGate.release();
        release.release();
        boolean interrupted = false;
        try {
            long left = timeoutNanos - (System.nanoTime() - waitingSince);
            while (stillHeld(transactions) && left > 0L) {
                stop.check();
                if (waiter != null && System.nanoTime() - began >= deadlockNanos
                        && isDeadlockVictim(waiter, waitingWith)) {
                    throw deadlock(waitingQueryId);
                }
                release.pause(Math.max(1L, Math.min(POLL_MILLIS, TimeUnit.NANOSECONDS.toMillis(left))));
                left = timeoutNanos - (System.nanoTime() - waitingSince);
            }
            // What came while the statement waited ends it although the lock is free by now: an abort of its session
            // that the holder's end overtook ends it as one that came first does.
            if (!stillHeld(transactions)) {
                stop.check();
            }
        } catch (final InterruptedException interruption) {
            Thread.currentThread().interrupt();
            interrupted = true;
        } finally {
            if (waiter != null) {
                waiter.endWaiting();
            }
            for (final Transaction outer : waitingWith) {
                outer.endWaiting();
            }
            release.reacquire();
        }
        // An interrupted wait ends the statement as a cancel does, not as the timeout running out.
        if (interrupted) {
            throw stop.interrupted();
        }
        // What came while the statement stood in line for the engine ends it as what came while it waited: an abort
        // of its transaction that another session carried out then would leave it running again into a transaction
        // that is over. It holds the engine by now, and nothing more can come before it runs.
        stop.check();
        if (stillHeld(transactions)) {
            throw refusal("is limited to " + timeoutSeconds + " seconds.", waitingQueryId);
        }
    }

    /** Whether the holder is the enclosing scope's transaction, which goes on only once this one has ended. */
    private boolean enclosesOwn(final Transaction own) {
        for (Transaction outer = own == null ? null : own.getOuter(); outer != null; outer = outer.getOuter()) {
            if (outer == holder) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the waiter's wait closes a cycle of waits - the holder waits, directly or through other transactions,
     * for the waiter - in which no transaction began waiting after it: the most recent waiting statement of a deadlock
     * is the one refused. A transaction set aside for the waiter's work, and one an enclosing scope began, waits as the
     * waiter does.
     */
    private boolean isDeadlockVictim(final Transaction waiter, final List<Transaction> waitingWith) {
        final long since = waiter.getWaitingOnSince();
        final Map<Transaction, Boolean> seen = new IdentityHashMap<>();
        Transaction next = holder;
        while (next != null && next != waiter && !waitingWith.contains(next)
                && seen.put(next, Boolean.TRUE) == null) {
            final Transaction waitsOn = next.getWaitingOn();
            if (waitsOn == null || next.getWaitingOnSince() - since > 0L) {
                return false;
            }
            next = waitsOn;
        }
        return next == waiter || waitingWith.contains(next);
    }

    private RuntimeException deadlock(final String waitingQueryId) {
        final String holding = stream != null ? holder.streamLockQueryId(stream)
            : holder.lockQueryId(fullyQualifiedName);
        return new RuntimeException("Statement '" + holding + "' has locked " + (stream != null ? "stream" : "table")
            + " '" + tableName + "' in transaction " + holder.getPublicId()
            + " and this lock has not yet been released.\n"
            + "Your statement '" + waitingQueryId + "' was aborted because a deadlock with this lock was detected.");
    }

    /** Whether the holder is still open; what it has written is its own thread's to read while it runs. */
    private boolean stillHeld(final TransactionManager transactions) {
        return transactions.getActiveTransactions().contains(holder);
    }

    private RuntimeException refusal(final String waiting, final String waitingQueryId) {
        final String holding = stream != null ? holder.streamLockQueryId(stream)
            : holder.lockQueryId(fullyQualifiedName);
        return new RuntimeException("Statement '" + holding + "' has locked " + (stream != null ? "stream" : "table")
            + " '" + tableName + "' in transaction " + holder.getPublicId()
            + " and this lock has not yet been released.\n"
            + "Your statement '" + waitingQueryId + "' was aborted because waiting for this lock " + waiting);
    }
}
