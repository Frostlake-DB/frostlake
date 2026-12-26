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

import dev.frostlake.EngineThreadLocal;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.stream.StreamManager;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class TransactionManager {

    private static final Logger logger = LoggerFactory.getLogger(TransactionManager.class);

    private final AtomicLong transactionIdGenerator;
    private final Map<Long, Transaction> activeTransactions;
    private final ThreadLocal<Transaction> currentTransaction;
    // Transactions SYSTEM$ABORT_TRANSACTION ended while a session still held them, by id, and the one this
    // thread's session holds: every statement of that session is refused until it issues a COMMIT or a ROLLBACK.
    private final Map<Long, Transaction> abortedTransactions = new ConcurrentHashMap<>();
    private final ThreadLocal<Transaction> abortedCurrent = new EngineThreadLocal<>();
    /** The transactions set aside on this thread, whose statements go on once the work that runs now ends. */
    private final ThreadLocal<List<Transaction>> asideHere = new EngineThreadLocal<List<Transaction>>();
    private final Catalog catalog;
    private final StorageEngine storageEngine;

    /** How many tables were set aside for the transactions that wrote them (see setAsideIfWritten). */
    private final AtomicLong setAsideCount = new AtomicLong();
    /** Set-aside storage of purged versions, kept until no open transaction has written it (see discardWhenUnwritten). */
    private final Set<String> heldSetAside = ConcurrentHashMap.newKeySet();
    private StreamManager streamManager;
    private final Object streamLocking = new Object();
    private WalSink walSink;   // durability hook: receives a transaction's statements when it commits

    /** How a scope that did not begin the transaction is refused a COMMIT, a ROLLBACK or a statement that commits. */
    public static final String OTHER_SCOPE =
        "Modifying a transaction that has started at a different scope is not allowed.";

    /** How a block or a procedure that ends with a transaction of its own still open is refused. */
    public static final String SCOPE_LEFT_OPEN = "Stored procedure execution error: "
        + "Scoped transaction started in stored procedure is incomplete and it was rolled back.";

    // How deep this thread's statement is in transaction scopes: 0 for a statement of the session's own, one more
    // inside each block statement, procedure body and text that is a block. A scope is over before its statement
    // is, so the depth is the thread's and not the session's.
    private final ThreadLocal<Integer> scopeDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return Integer.valueOf(0);
        }
    };

    /** The engine is shutting down: statements waiting for table locks end. */
    public void shutDown() {
        shutDown = true;
    }

    /** Whether the engine is shutting down. */
    public boolean isShutDown() {
        return shutDown;
    }

    public TransactionManager(final Catalog catalog, final StorageEngine storageEngine) {
        this.transactionIdGenerator = new AtomicLong(1);
        this.activeTransactions = new ConcurrentHashMap<>();
        this.currentTransaction = new EngineThreadLocal<>();
        this.catalog = catalog;
        this.storageEngine = storageEngine;
    }

    /** Wire the engine's StreamManager so committed deferred changes emit CDC events at apply time. */
    public void setStreamManager(final StreamManager streamManager) {
        this.streamManager = streamManager;
        if (streamManager != null) {
            streamManager.setTransactions(this);
        }
    }

    /** Wire the engine's write-ahead log so a committed transaction's statements are made durable on commit
     *  (null when {@code durability.walEnabled} is off, in which case nothing is logged). */
    public void setWalSink(final WalSink walSink) {
        this.walSink = walSink;
    }

    /**
     * Carries a renamed user into the transactions its sessions hold open: SHOW TRANSACTIONS names the user as it is
     * called now.
     *
     * @param from the user's name before, as the catalog kept it
     * @param to   its name now
     */
    public void renameUser(final String from, final String to) {
        for (final Transaction open : getActiveTransactions()) {
            if (from.equals(open.getUser())) {
                open.setUser(to);
            } else if (from.toUpperCase(Locale.ROOT).equals(open.getUser())) {
                open.setUser(to.toUpperCase(Locale.ROOT));
            }
        }
    }

    public Transaction beginTransaction() {
        final long txnId = transactionIdGenerator.getAndIncrement();
        final Transaction txn = new Transaction(txnId, catalog, storageEngine, streamManager);
        // The session the statement runs in owns the transaction: its number is what SHOW TRANSACTIONS and
        // SHOW LOCKS print, and each session's differs.
        if (sessionContext != null) {
            txn.setSessionNumber(sessionContext.getSessionNumber());
            txn.setUser(sessionContext.getDisplayUser());
        }
        txn.setStatementScoped(isAutoCommit());
        txn.setComputing(OptimisticWrite.gate());
        if (!txn.isStatementScoped()) {
            // Under AUTOCOMMIT = FALSE the transaction a statement opens is its scope's, as one a BEGIN opens is: a
            // block or a procedure that leaves it open is refused for it (live-verified).
            txn.setScope(scopeDepth.get().intValue());
        }
        activeTransactions.put(txnId, txn);
        currentTransaction.set(txn);
        return txn;
    }

    /** Begin (or promote the current auto-started) transaction to explicit — an explicit BEGIN suspends
     *  statement-end autocommit until COMMIT/ROLLBACK (Snowflake semantics). */
    public void beginExplicitTransaction() {
        beginExplicitTransaction(null);
    }

    /** As {@link #beginExplicitTransaction()}, naming the transaction: {@code BEGIN NAME <name>} puts that
     *  name in SHOW TRANSACTIONS' name cell in place of the UUID an unnamed one carries. */
    public void beginExplicitTransaction(final String name) {
        Transaction txn = currentTransaction.get();
        final int depth = scopeDepth.get().intValue();
        if (txn != null && txn.isExplicit() && txn.getScope() < depth) {
            // An enclosing scope's transaction is open: this scope's BEGIN starts one of its own beside it, which
            // commits and rolls back by itself and sees nothing the other has not committed. The enclosing one
            // waits until this one ends (live-verified).
            final Transaction outer = txn;
            currentTransaction.remove();
            txn = beginTransaction();
            txn.setOuter(outer);
        } else if (txn == null) {
            txn = beginTransaction();
        }
        if (!txn.isExplicit()) {
            txn.setScope(depth);
        }
        txn.setExplicit(true);
        if (name != null) {
            txn.setName(name);
        }
    }

    /**
     * Enters a transaction scope: a block statement, a procedure's body or a text that is a block starts running.
     * A transaction is the scope's that began it — a scope inside may add to it and may not end it — and a scope
     * that begins one while an enclosing scope's is open gets a transaction of its own (live-verified).
     */
    public void enterScope() {
        scopeDepth.set(Integer.valueOf(scopeDepth.get().intValue() + 1));
    }

    /**
     * How many scopes are running on this thread, the innermost included: the level of the body that is running,
     * zero for a statement the session sends on its own.
     *
     * @return the depth {@link #enterScope} has reached
     */
    public int scopeDepth() {
        return scopeDepth.get().intValue();
    }

    /**
     * Leaves the scope {@link #enterScope} entered. A transaction the scope began and left open is rolled back
     * here - one a BEGIN opened, and under AUTOCOMMIT = FALSE one its first write opened - and the enclosing scope's
     * transaction it was begun beside is the session's again.
     *
     * @return whether the scope left a transaction of its own open, which its statement reports as
     *         {@link #SCOPE_LEFT_OPEN}
     */
    public boolean exitScope() {
        final int depth = scopeDepth.get().intValue();
        // The scope is left whatever ending its transaction raises, an Error too: a depth that stayed raised would
        // count against every later body of the thread.
        try {
            final Transaction txn = currentTransaction.get();
            boolean leftOpen = false;
            if (depth > 0 && txn != null && (txn.isExplicit() || !txn.isStatementScoped())
                    && txn.getScope() >= depth) {
                leftOpen = true;
                try {
                    rollback();
                } catch (final RuntimeException rollbackFailure) {
                    logger.warn("Could not roll back a transaction a scope left open: {}",
                        rollbackFailure.getMessage());
                }
            }
            final Transaction aborted = txn == null ? abortedCurrent.get() : null;
            if (depth > 0 && aborted != null && aborted.getOuter() != null && aborted.getScope() >= depth) {
                // The scope's own transaction, begun beside an enclosing scope's, was aborted and never
                // acknowledged: it ends with its scope, and the enclosing one is the session's again.
                acknowledgeAborted();
            }
            return leftOpen;
        } finally {
            scopeDepth.set(Integer.valueOf(Math.max(0, depth - 1)));
        }
    }

    /**
     * Leaves the scope {@link #enterScope} entered at a level, as {@link #exitScope()} does, and with it every scope
     * inside it that an Error kept from being left - the stack ran out while it unwound - so that the thread's
     * depth is the enclosing scope's again. Nothing is left where the scope was never entered.
     *
     * @param level the depth the scope is entered at: one more than {@link #scopeDepth} answered before it was, so
     *              that a caller tells it before it enters the scope and leaves it whatever entering it raised
     * @return whether the scope left a transaction of its own open
     */
    public boolean exitScope(final int level) {
        final int depth = scopeDepth.get().intValue();
        if (depth < level) {
            return false;
        }
        if (depth > level) {
            scopeDepth.set(Integer.valueOf(level));
        }
        return exitScope();
    }

    /**
     * Refuses a statement that would end the open transaction from a scope that did not begin it: a COMMIT, a
     * ROLLBACK or a statement that commits, in a block or a procedure called while its caller's transaction is
     * open (live-verified).
     */
    public void requireOwnScope() {
        final Transaction txn = currentTransaction.get();
        if (txn != null && txn.isExplicit() && txn.getScope() != scopeDepth.get().intValue()) {
            throw new RuntimeException(OTHER_SCOPE);
        }
    }

    /** The transaction that ended was begun beside an enclosing scope's: that one is the thread's again. */
    private void resumeOuter(final Transaction ended) {
        final Transaction outer = ended.getOuter();
        if (outer != null) {
            ended.setOuter(null);
            bind(outer);
        }
    }

    /** True if an explicit (BEGIN-started) transaction is currently active. */
    public boolean isExplicitTransaction() {
        final Transaction txn = currentTransaction.get();
        return txn != null && txn.isExplicit();
    }

    /**
     * Whether the current transaction outlives the statement running in it: one an explicit BEGIN opened, or the
     * implicit one a session with AUTOCOMMIT off holds open until its COMMIT or ROLLBACK. A statement that fails in
     * it undoes only itself and leaves it open, explicit or implicit alike: "the changes made by that failed
     * statement are rolled back. However, the transaction stays active" (live-verified with AUTOCOMMIT off, a
     * refused DDL included).
     *
     * @return whether such a transaction is open
     */
    public boolean isLastingTransaction() {
        final Transaction txn = currentTransaction.get();
        return txn != null && (txn.isExplicit() || !isAutoCommit());
    }

    // Session AUTOCOMMIT setting. Lives here (not on the engine facade) so statement-end autocommit can
    // run at EVERY statement chokepoint — top-level execute() and each statement inside a stored
    // procedure, which Snowflake commits individually unless an explicit BEGIN is open.
    private volatile boolean autoCommit = true;
    /** Set once the engine shuts down: a statement waiting for a table lock ends instead of waiting on. */
    private volatile boolean shutDown;
    // Per-thread session override, mirroring Catalog's session scope: the concurrent front-end applies
    // each session's autocommit mode around its statement so parallel read-locked statements from
    // different sessions cannot see (or capture back) each other's mode. No entry → the shared field.
    private final ThreadLocal<Boolean> sessionAutoCommit = new ThreadLocal<>();

    /** Begin a per-thread autocommit scope; end it with {@link #clearSessionAutoCommit()}. */
    public void beginSessionAutoCommit(final boolean value) {
        sessionAutoCommit.set(Boolean.valueOf(value));
    }

    /** End this thread's autocommit scope (idempotent). Read the final value via {@link #isAutoCommit()} first. */
    public void clearSessionAutoCommit() {
        sessionAutoCommit.remove();
    }

    public void setAutoCommit(final boolean autoCommit) {
        if (sessionAutoCommit.get() != null) {
            sessionAutoCommit.set(Boolean.valueOf(autoCommit));
            return;
        }
        this.autoCommit = autoCommit;
    }

    public boolean isAutoCommit() {
        final Boolean scoped = sessionAutoCommit.get();
        return scoped != null ? scoped.booleanValue() : autoCommit;
    }

    /**
     * Statement-end autocommit: commit the current implicit transaction, if any. No-op when autocommit
     * is off or an explicit BEGIN suspended it (Snowflake semantics). Call after each completed
     * statement — the top-level engine entry point does, and so does the procedural executor for each
     * statement inside a BEGIN…END body (a stored procedure does NOT wrap its statements in one
     * transaction; leaving the implicit transaction open let a later same-row DELETE consolidate away a
     * buffered INSERT, so append-only streams missed changes that Snowflake captures).
     */
    public void autocommitStatementEnd() {
        if (atomicSectionDepth.get() > 0) {
            // A procedure running as part of an ENCLOSING statement (TABLE(proc()) in a FROM clause):
            // its statements execute inside that statement's transaction, so the per-statement
            // autocommit must not commit — the enclosing INSERT/MERGE still owns the write set.
            return;
        }
        // isAutoCommit(), not the global field: a JDBC session's autocommit=false lives in the
        // per-thread scope, and reading the field directly committed its statements regardless.
        if (isAutoCommit() && hasActiveTransaction() && !isExplicitTransaction()) {
            commit();
        }
    }

    // Depth of nested atomic sections (per thread): while > 0, autocommitStatementEnd() is a no-op.
    private final ThreadLocal<Integer> atomicSectionDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return 0;
        }
    };

    /**
     * Whether this thread runs inside a section whose statements do not commit by themselves.
     *
     * @return true inside an atomic section
     */
    public boolean inAtomicSection() {
        return atomicSectionDepth.get() > 0;
    }

    /** Enter a section whose statements must not autocommit the enclosing statement's transaction. */
    public void beginAtomicSection() {
        atomicSectionDepth.set(atomicSectionDepth.get() + 1);
    }

    public void endAtomicSection() {
        final int depth = atomicSectionDepth.get();
        if (depth > 0) {
            atomicSectionDepth.set(depth - 1);
        }
    }

    /**
     * Follows tables whose storage moved to another key in every open transaction's buffered changes, whichever
     * session's they are (see {@link TransactionWriteSet#retarget}). Another session's transaction is reached under
     * its own monitor, and its write set under the write set's: it may be writing changes to other tables meanwhile.
     *
     * @param moved the old key of each moved table, mapped to its new one
     */
    public void tablesMoved(final Map<String, String> moved) {
        if (moved.isEmpty()) {
            return;
        }
        for (final Transaction txn : getActiveTransactions()) {
            // A transaction that holds none of the tables has nothing to follow, and may be at work (see
            // Transaction#concerns).
            boolean holds = false;
            for (final String table : moved.keySet()) {
                holds = holds || txn.concerns(table);
            }
            if (!holds) {
                continue;
            }
            // In one step under the transaction's monitor: the transaction may be writing changes to tables of
            // another database at this moment, and its lock and log entries follow the write set's together.
            synchronized (txn) {
                txn.getWriteSet().retarget(moved);
                txn.retargetClaims(moved);
                txn.retargetTableLocks(moved);
                txn.retargetLogs(moved);
            }
        }
    }

    /**
     * A table is dropped or replaced while another session's open transaction has written it: that transaction's
     * changes belong to the table it wrote, never to one that takes its name, and its COMMIT applies them there
     * (live-verified) — so the table's storage is set aside under a key no live table has, and the transaction's
     * buffered changes follow it there. With no other transaction having written it, nothing is set aside and the
     * caller drops the storage.
     *
     * @param fullyQualifiedName the table's storage name
     * @return the key the storage was set aside under, or null when the caller drops it
     */
    public String setAsideIfWritten(final String fullyQualifiedName) {
        // No other session's transaction reaches a session's own temporary table, whatever wrote its name.
        if (storageEngine.isOwnSessionTable(fullyQualifiedName)) {
            return null;
        }
        final Transaction own = currentTransaction.get();
        boolean written = false;
        for (final Transaction open : activeTransactions.values()) {
            written = written || open != own && open.concerns(fullyQualifiedName)
                && open.hasWritten(fullyQualifiedName);
        }
        if (!written) {
            return null;
        }
        final String key = fullyQualifiedName + "#SET_ASIDE_" + setAsideCount.incrementAndGet();
        storageEngine.retireTable(fullyQualifiedName, key);
        tablesMoved(Collections.singletonMap(fullyQualifiedName, key));
        return key;
    }

    /**
     * Whether an open transaction has written the storage of this name, a table's that was set aside among them.
     *
     * @param storageName the storage's name
     * @return whether one has
     */
    public boolean isWrittenByOpenTransaction(final String storageName) {
        for (final Transaction open : activeTransactions.values()) {
            if (open.hasWritten(storageName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lets go of a table's storage set aside for the transactions that wrote it, whose dropped version is purged: at
     * once when no open transaction has written it, else once the last that has ends — its COMMIT still applies its
     * changes there.
     *
     * @param storageName the key the storage was set aside under
     */
    public void discardWhenUnwritten(final String storageName) {
        if (isWrittenByOpenTransaction(storageName)) {
            heldSetAside.add(storageName);
        } else {
            storageEngine.discardRetired(storageName);
        }
    }

    /** Lets go of the held set-aside storage no open transaction has written any more (see discardWhenUnwritten). */
    private void releaseHeldStorage() {
        if (heldSetAside.isEmpty()) {
            return;
        }
        for (final String held : new ArrayList<>(heldSetAside)) {
            if (!isWrittenByOpenTransaction(held) && heldSetAside.remove(held)) {
                storageEngine.discardRetired(held);
            }
        }
    }

    /** Removes an ended transaction from the open ones, and lets go of the storage only it held. */
    private void ended(final Transaction txn) {
        activeTransactions.remove(txn.getId());
        releaseHeldStorage();
    }

    /**
     * Discard any buffered (uncommitted) writes for a table being dropped or replaced, so a later COMMIT
     * doesn't try to flush them to storage that no longer exists — and so a drop-then-recreate of the same
     * name within one transaction doesn't resurrect the pre-drop rows. No-op when there is no active
     * transaction or the immediate-apply path left the write set empty. Called from the DROP/CREATE-OR-REPLACE
     * handlers, which remove the storage in the same step.
     */
    public void discardBufferedWritesFor(final String fullyQualifiedTableName) {
        final Transaction txn = currentTransaction.get();
        if (txn != null) {
            txn.getWriteSet().forgetTable(fullyQualifiedTableName);
            txn.dropClaim(fullyQualifiedTableName);
        }
    }

    private dev.frostlake.security.SessionContext sessionContext;

    /** Wire the owning session so LAST_TRANSACTION can answer the completed id. */
    public void setSessionContext(final dev.frostlake.security.SessionContext sessionContext) {
        this.sessionContext = sessionContext;
    }

    /**
     * Record a transaction for a statement that ran as one of its own without this manager seeing it begin: a
     * CREATE TABLE … AS SELECT, a table CLONE, a CREATE STREAM and a COPY into a table each do, and
     * LAST_TRANSACTION answers a new id after them. Inside an open transaction nothing is recorded: that
     * transaction's own end is.
     */
    public void recordStatementTransaction() {
        if (sessionContext == null || currentTransaction.get() != null) {
            return;
        }
        final Transaction txn = new Transaction(transactionIdGenerator.getAndIncrement(), catalog, storageEngine,
            streamManager);
        sessionContext.setLastTransactionId(String.valueOf(txn.getPublicId()));
    }

    /** Record the id of a transaction that is about to complete (commit or rollback). */
    private void publishCompletion(final Transaction txn) {
        if (txn != null && sessionContext != null) {
            sessionContext.setLastTransactionId(String.valueOf(txn.getPublicId()));
        }
    }

    /**
     * The open transaction of a public id, whichever session began it.
     *
     * @param publicId the id CURRENT_TRANSACTION() answers inside the transaction
     * @return the transaction, or null when none of that id is open
     */
    public Transaction openTransaction(final long publicId) {
        for (final Transaction open : activeTransactions.values()) {
            if (open.getPublicId() == publicId) {
                return open;
            }
        }
        return null;
    }

    /**
     * Ends the open transaction of a public id on behalf of whoever names it — the caller's own or another
     * session's (live-verified): its writes are rolled back and its locks released at once. The session that held
     * it is left holding an aborted transaction, and each of its statements is refused until it issues a COMMIT,
     * which fails, or a ROLLBACK. A transaction a running block began and ends this way is simply over: the block
     * goes on outside any transaction. An autocommit statement's own transaction is that statement's to end: SHOW
     * TRANSACTIONS lists it, but it is not aborted (live-verified).
     *
     * @param publicId    the id CURRENT_TRANSACTION() answers inside the transaction
     * @param insideBlock whether a Snowflake Scripting block or a procedure is running the abort
     * @return whether a transaction of that id was open
     */
    public boolean abort(final long publicId, final boolean insideBlock) {
        final Transaction named = openTransaction(publicId);
        if (named == null || named.isStatementScoped()) {
            return false;
        }
        // The user the refusal names is the one CURRENT_USER() names in the aborting session.
        named.setAbortedBy(sessionContext != null ? sessionContext.getDisplayUser() : null);
        final boolean own = named == currentTransaction.get();
        try {
            named.rollback();
            named.setState(TransactionState.ROLLED_BACK);
        } finally {
            ended(named);
            if (own) {
                currentTransaction.remove();
            }
        }
        if (own && insideBlock && named.isBegunInBlock()) {
            publishCompletion(named);
            resumeOuter(named);
            return true;
        }
        abortedTransactions.put(named.getId(), named);
        if (own) {
            abortedCurrent.set(named);
        }
        return true;
    }

    /**
     * The transaction this thread's statement runs in, when SYSTEM$ABORT_TRANSACTION ended it while the request held
     * nothing of the engine - it waited for another session's lock, or stood between two statements of a block: the
     * thread then holds it as aborted, as the session's next request does.
     *
     * @return the aborted transaction, or null while it is open or the statement runs in none
     */
    public Transaction abortedWhileWaiting() {
        final Transaction txn = currentTransaction.get();
        if (txn == null || abortedTransactions.get(txn.getId()) != txn) {
            return null;
        }
        currentTransaction.remove();
        abortedCurrent.set(txn);
        return txn;
    }

    /** The transaction this thread's session holds although it was aborted, or null when it holds none. */
    public Transaction getAbortedTransaction() {
        return abortedCurrent.get();
    }

    /**
     * Lets go of the aborted transaction this thread's session holds, which a COMMIT or a ROLLBACK does. The
     * transaction is the session's last from then on, and the enclosing scope's transaction it was begun beside,
     * which waited for it, is the session's again.
     *
     * @return the transaction, or null when the session held none
     */
    public Transaction acknowledgeAborted() {
        final Transaction aborted = abortedCurrent.get();
        if (aborted != null) {
            abortedCurrent.remove();
            abortedTransactions.remove(aborted.getId());
            publishCompletion(aborted);
            resumeOuter(aborted);
        }
        return aborted;
    }

    public void commit() {
        final StatementCancellation committing = StatementCancellation.beginWhole();
        try {
            commitWhole();
        } finally {
            StatementCancellation.endWhole(committing);
        }
    }

    private void commitWhole() {
        // One that another session aborted while this request held nothing of the engine is the aborted one.
        abortedWhileWaiting();
        final Transaction txn = currentTransaction.get();
        if (txn == null) {
            final Transaction aborted = acknowledgeAborted();
            if (aborted != null) {
                throw new RuntimeException(TransactionAbortedMessages.commitFailed(aborted));
            }
        }
        publishCompletion(txn);
        if (txn == null) {
            throw new RuntimeException("No active transaction");
        }

        if (txn.getState() != TransactionState.ACTIVE) {
            throw new RuntimeException("Transaction is not active");
        }

        // Judged before the log keeps the transaction and before any table is written: what is refused here leaves
        // no trace in either.
        try {
            txn.requireApplicable(this);
        } catch (final RuntimeException refused) {
            final RuntimeException notApplied = new RuntimeException("Failed to commit transaction", refused);
            endUnapplied(txn, TransactionState.FAILED, notApplied);
            throw notApplied;
        }

        // Durability: the transaction's record is appended to the write-ahead log and forced to disk BEFORE its
        // writes apply. A commit the log could not keep fails whole: it is rolled back, so no session reads or builds
        // on rows a restart would not bring back. Appending after the apply left a failed commit's rows visible.
        final List<String> walStatements = txn.getWalStatements();
        AppendedRecord record = null;
        if (walSink != null && !walStatements.isEmpty()) {
            try {
                record = walSink.appendTransaction(walStatements, txn.getWalInstants(), txn.getWalContexts());
            } catch (final RuntimeException notLogged) {
                endUnapplied(txn, TransactionState.ROLLED_BACK, notLogged);
                throw notLogged;
            } catch (final Error notLogged) {
                endUnapplied(txn, TransactionState.ROLLED_BACK, new RuntimeException(notLogged));
                throw notLogged;
            }
        }
        try {
            // Apply all changes
            txn.commit();
            txn.setState(TransactionState.COMMITTED);
            showStatements(txn);
        } catch (final Exception e) {
            txn.setState(TransactionState.FAILED);
            throw notApplied(record, e);
        } catch (final Error e) {
            txn.setState(TransactionState.FAILED);
            final RuntimeException uncertain = notApplied(record, e);
            if (uncertain.getSuppressed().length > 0) {
                throw uncertain;
            }
            throw e;
        } finally {
            ended(txn);
            currentTransaction.remove();
            resumeOuter(txn);
            ScriptedRequest.transactionEnded();
        }
    }

    /** The statements that ran inside a transaction became visible as it committed, not when each one finished. */
    private void showStatements(final Transaction txn) {
        try {
            final LocalDateTime committedAt = LocalDateTime.now(ZoneOffset.UTC);
            for (final QueryHistory statement : txn.getStatements()) {
                statement.setVisibleFrom(committedAt);
                statement.markVisibleSequence();
            }
        } catch (final RuntimeException notShown) {
            // The transaction is committed: its rows stand, and the log holds it.
            logger.error("The query history of a committed transaction could not be completed", notShown);
        }
    }

    /**
     * The failure of a commit whose writes did not apply, once its record is out of the log: what the session is told
     * and what a restart does are then one thing. Where the record could not be taken out the failure says so.
     */
    private static RuntimeException notApplied(final AppendedRecord record, final Throwable failure) {
        if (record != null) {
            try {
                record.takeBack();
            } catch (final RuntimeException stands) {
                final RuntimeException uncertain = new RuntimeException("Failed to commit transaction: "
                    + stands.getMessage(), failure);
                uncertain.addSuppressed(stands);
                return uncertain;
            }
        }
        return new RuntimeException("Failed to commit transaction", failure);
    }

    /**
     * Ends a transaction whose COMMIT failed before anything was written, rolled back whole. The failure is the one
     * reported; a rollback failing after it rides along.
     */
    private void endUnapplied(final Transaction txn, final TransactionState state, final RuntimeException failure) {
        try {
            txn.rollback();
            txn.setState(state);
        } catch (final RuntimeException notRolledBack) {
            failure.addSuppressed(notRolledBack);
        } finally {
            ended(txn);
            currentTransaction.remove();
            resumeOuter(txn);
            ScriptedRequest.transactionEnded();
        }
    }

    public void rollback() {
        abortedWhileWaiting();
        final Transaction txn = currentTransaction.get();
        if (txn == null && acknowledgeAborted() != null) {
            return;
        }
        publishCompletion(txn);
        if (txn == null) {
            throw new RuntimeException("No active transaction");
        }

        try {
            txn.rollback();
            txn.setState(TransactionState.ROLLED_BACK);
        } finally {
            ended(txn);
            currentTransaction.remove();
            resumeOuter(txn);
            ScriptedRequest.transactionEnded();
        }
    }

    /**
     * Rolls back a transaction its session left open as the session ends, from whichever thread ends it: its writes
     * undone and its locks released, and nothing kept of it, since no session is left to hold it. The thread's own
     * session records nothing of it.
     *
     * @param left the transaction
     */
    public void rollBackLeft(final Transaction left) {
        try {
            left.rollback();
            left.setState(TransactionState.ROLLED_BACK);
        } finally {
            ended(left);
        }
    }

    /**
     * Undoes the transaction a failed statement began under AUTOCOMMIT = FALSE.
     *
     * @param leaveOpen whether the session's transaction stays open, holding nothing
     */
    public void restartEmpty(final boolean leaveOpen) {
        rollbackUnrecorded();
        if (leaveOpen) {
            beginTransaction().setLeftByFailure(true);
        }
    }

    /**
     * Roll back the current transaction without recording it as the session's last: the transaction was begun
     * for a statement that then never ran.
     */
    public void rollbackUnrecorded() {
        final Transaction txn = currentTransaction.get();
        if (txn == null) {
            throw new RuntimeException("No active transaction");
        }
        try {
            txn.rollback();
            txn.setState(TransactionState.ROLLED_BACK);
        } finally {
            ended(txn);
            currentTransaction.remove();
            resumeOuter(txn);
        }
    }

    // Snowflake has no SAVEPOINT statement, and the default deferred-apply path does not populate the
    // per-operation undo log a savepoint rollback would replay — so these silently did nothing rather
    // than partially rolling back. Reject them explicitly (consistent with supportsSavepoints() == false
    // and the JDBC savepoint methods, which also throw) instead of pretending they took effect.
    public void setSavepoint(final String name) {
        throw new UnsupportedOperationException("Savepoints are not supported");
    }

    public void rollbackToSavepoint(final String name) {
        throw new UnsupportedOperationException("Savepoints are not supported");
    }

    public void releaseSavepoint(final String name) {
        throw new UnsupportedOperationException("Savepoints are not supported");
    }

    /**
     * A table's rows as this thread's transaction is to read them where DML applies at once: the rows stored, which
     * hold its own writes, without what the other open transactions wrote - rows that are not committed and may
     * never be. What reads committed rows where every write stands in the table at once - a hybrid table's foreign
     * keys - reads them here.
     *
     * @param fullyQualifiedName the table's storage name
     * @return the rows
     */
    public List<Row> rowsWithoutOpenWrites(final String fullyQualifiedName) {
        final TableStorage stored = storageEngine.getTableStorage(fullyQualifiedName);
        final List<Transaction> writers = openWritersOf(fullyQualifiedName);
        if (writers.isEmpty()) {
            return new ArrayList<>(stored.scan());
        }
        return new ArrayList<>(withoutWritesOf(writers, fullyQualifiedName, stored, null).values());
    }

    /**
     * The rows of a table that other open transactions deleted or changed where DML applies at once, as they were:
     * the table no longer holds them, and they are committed still, so a key one of them holds is not free.
     *
     * @param fullyQualifiedName the table's storage name
     * @return the rows, none where no other open transaction wrote the table
     */
    public List<Row> rowsOpenWritesTook(final String fullyQualifiedName) {
        final List<Transaction> writers = openWritersOf(fullyQualifiedName);
        if (writers.isEmpty()) {
            return Collections.emptyList();
        }
        final Map<Long, Row> standing = new LinkedHashMap<>();
        final Map<Long, Row> left = withoutWritesOf(writers, fullyQualifiedName,
            storageEngine.getTableStorage(fullyQualifiedName), standing);
        final List<Row> taken = new ArrayList<>();
        for (final Map.Entry<Long, Row> row : left.entrySet()) {
            if (standing.get(row.getKey()) != row.getValue()) {
                taken.add(row.getValue());
            }
        }
        return taken;
    }

    /** The other open transactions that logged a write to a table that applied at once. */
    private List<Transaction> openWritersOf(final String fullyQualifiedName) {
        final Transaction own = currentTransaction.get();
        final List<Transaction> writers = new ArrayList<>();
        for (final Transaction open : activeTransactions.values()) {
            if (open != own && open.loggedWritesTo(fullyQualifiedName)) {
                writers.add(open);
            }
        }
        return writers;
    }

    /**
     * A table's rows by identity with the logged writes of some transactions taken back.
     *
     * @param standing takes the rows as they are stored, by identity, or null
     */
    private static Map<Long, Row> withoutWritesOf(final List<Transaction> writers, final String fullyQualifiedName,
                                                  final TableStorage stored, final Map<Long, Row> standing) {
        final List<Long> ids = new ArrayList<>();
        final List<Row> rows = stored.scanWithIds(ids);
        final Map<Long, Row> left = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            left.put(ids.get(i), rows.get(i));
        }
        if (standing != null) {
            standing.putAll(left);
        }
        for (final Transaction writer : writers) {
            writer.takeLoggedWritesFrom(fullyQualifiedName, left);
        }
        return left;
    }

    public Transaction getCurrentTransaction() {
        return currentTransaction.get();
    }

    /**
     * Sets this thread's transaction aside for work that runs as a session of its own: a task's run, an alert's
     * evaluation, a pipe's load. Such work never joins the caller's transaction, so the caller's ROLLBACK cannot
     * undo it. It starts with no transaction, with autocommit on whatever the caller's session chose, and outside
     * any atomic section and transaction scope, so each of its statements commits at its end. Hand the answer back to
     * {@link #resumeTransaction}.
     *
     * @return what was set aside
     */
    public SetAsideTransaction setAsideTransaction() {
        final Transaction held = currentTransaction.get() != null ? currentTransaction.get() : abortedCurrent.get();
        final SetAsideTransaction aside = new SetAsideTransaction(held, sessionAutoCommit.get(),
            atomicSectionDepth.get(), scopeDepth.get().intValue());
        if (held != null) {
            if (asideHere.get() == null) {
                asideHere.set(new ArrayList<Transaction>());
            }
            asideHere.get().add(held);
        }
        currentTransaction.remove();
        abortedCurrent.remove();
        sessionAutoCommit.set(Boolean.TRUE);
        atomicSectionDepth.set(0);
        scopeDepth.set(Integer.valueOf(0));
        return aside;
    }

    /**
     * The transactions {@link #setAsideTransaction} set aside on this thread and nothing has put back yet. None of
     * them can end before the work running now does.
     *
     * @return the transactions, the outermost first
     */
    List<Transaction> setAsideHere() {
        final List<Transaction> here = asideHere.get();
        return here != null ? here : Collections.<Transaction>emptyList();
    }

    /**
     * The open transactions of the running statement's own session among those {@link #setAsideTransaction} set
     * aside on this thread: a transaction a text of several statements runs beside, whose statements commit on their
     * own. A lock of such a transaction is never let go while the statement runs, and the statement meets it although
     * its session holds it.
     *
     * @return the transactions, the outermost first
     */
    List<Transaction> setAsideOfOwnSession() {
        final List<Transaction> here = asideHere.get();
        if (here == null) {
            return Collections.<Transaction>emptyList();
        }
        final Long session = sessionContext == null ? null : Long.valueOf(sessionContext.getSessionNumber());
        final List<Transaction> own = new ArrayList<Transaction>();
        for (final Transaction aside : here) {
            if (aside.isLasting() && Objects.equals(session, aside.getSessionNumber())
                    && activeTransactions.containsKey(Long.valueOf(aside.getId()))) {
                own.add(aside);
            }
        }
        return own;
    }

    /**
     * Puts back what {@link #setAsideTransaction} set aside. A transaction the work left open, because a statement
     * failed before its end or the work opened one and never committed it, is rolled back first, as the end of a
     * session rolls back what it left open.
     *
     * @param aside what was set aside
     */
    public void resumeTransaction(final SetAsideTransaction aside) {
        if (currentTransaction.get() != null) {
            try {
                rollback();
            } catch (final RuntimeException leftOpen) {
                logger.warn("Could not roll back a transaction left open by a task, alert or pipe: {}",
                    leftOpen.getMessage());
                currentTransaction.remove();
            }
        }
        // An aborted transaction the work left unacknowledged goes with the work.
        acknowledgeAbortedUnrecorded();
        if (aside.transaction() != null) {
            final List<Transaction> here = asideHere.get();
            if (here != null && here.remove(aside.transaction()) && here.isEmpty()) {
                asideHere.remove();
            }
            bind(aside.transaction());
        }
        if (aside.sessionAutoCommit() != null) {
            sessionAutoCommit.set(aside.sessionAutoCommit());
        } else {
            sessionAutoCommit.remove();
        }
        atomicSectionDepth.set(aside.atomicSectionDepth());
        scopeDepth.set(Integer.valueOf(aside.scopeDepth()));
    }

    /**
     * Whether this thread runs in a transaction: one it is bound to that is open, or was aborted and waits for its
     * session to acknowledge it. One another thread committed or rolled back meanwhile is over, though the thread's
     * binding to it is dropped only as its next statement begins (see {@link #dropEndedBinding}).
     *
     * @return whether a transaction is active
     */
    public boolean hasActiveTransaction() {
        final Transaction txn = currentTransaction.get();
        return txn != null && (activeTransactions.get(txn.getId()) == txn
            || abortedTransactions.get(txn.getId()) == txn);
    }

    /**
     * Binds a session's transaction to this thread for the statement about to run, or unbinds whatever the thread
     * held when the session has none. A transaction that was aborted since the session last ran is bound as that:
     * the session's statements are refused until it acknowledges it.
     *
     * @param transactionId the session's transaction, as {@link #getCurrentTransactionId} answered it, or null
     */
    public void setCurrentTransaction(final Long transactionId) {
        if (transactionId == null) {
            currentTransaction.remove();
            abortedCurrent.remove();
            return;
        }
        final Transaction txn = activeTransactions.get(transactionId);
        if (txn != null) {
            currentTransaction.set(txn);
            abortedCurrent.remove();
            return;
        }
        final Transaction aborted = abortedTransactions.get(transactionId);
        if (aborted != null) {
            currentTransaction.remove();
            abortedCurrent.set(aborted);
        }
    }

    /**
     * Drops this thread's binding to a transaction that has ended since the thread ran in it - committed or rolled
     * back from another thread, or acknowledged there after an abort: the thread's next statement runs in no
     * transaction, where it would otherwise write into one nothing commits any more. A transaction that is open,
     * or aborted and not yet acknowledged, stays bound.
     */
    public void dropEndedBinding() {
        final Transaction txn = currentTransaction.get();
        if (txn != null && activeTransactions.get(txn.getId()) != txn
                && abortedTransactions.get(txn.getId()) != txn) {
            currentTransaction.remove();
        }
        final Transaction aborted = abortedCurrent.get();
        if (aborted != null && abortedTransactions.get(aborted.getId()) != aborted) {
            abortedCurrent.remove();
        }
    }

    /** Binds a transaction this thread held before as what it is now: open, aborted, or gone. */
    private void bind(final Transaction txn) {
        if (activeTransactions.get(txn.getId()) == txn) {
            currentTransaction.set(txn);
        } else if (abortedTransactions.get(txn.getId()) == txn) {
            abortedCurrent.set(txn);
        }
    }

    private void acknowledgeAbortedUnrecorded() {
        final Transaction aborted = abortedCurrent.get();
        if (aborted != null) {
            abortedCurrent.remove();
            abortedTransactions.remove(aborted.getId());
        }
    }

    /**
     * Whether ending a session's transaction touches nothing but tables' rows (see
     * {@link Transaction#holdsRowsOnly}), and no storage set aside for open transactions waits to be let go, which
     * the end of one would read the others for.
     *
     * @param transactionId the session's transaction, or null
     * @return true when its COMMIT or ROLLBACK may run beside the statements other sessions compute
     */
    public boolean endsOverRowsOnly(final Long transactionId) {
        final Transaction txn = transactionId == null ? null : activeTransactions.get(transactionId);
        return txn != null && txn.holdsRowsOnly() && heldSetAside.isEmpty();
    }

    /**
     * Whether the transaction's end touches nothing but tables' rows and streams' records (see
     * {@link Transaction#endsOverRowsAndStreams}), with no table set aside for it.
     *
     * @param transactionId the session's transaction, or null
     * @return true when its COMMIT or ROLLBACK may run holding the engine's data alone
     */
    public boolean endsOverRowsAndStreams(final Long transactionId) {
        final Transaction txn = transactionId == null ? null : activeTransactions.get(transactionId);
        return txn != null && txn.endsOverRowsAndStreams() && heldSetAside.isEmpty();
    }

    /**
     * {@link #rowsToHold(Transaction)} for a session's open transaction, by its number: what a COMMIT or a
     * ROLLBACK sent for itself holds while it ends the transaction.
     *
     * @param transactionId the session's transaction, or null
     * @return what tells the tables; it tells of more than tables' rows where the transaction is not open
     */
    public RowsToHold rowsToHold(final Long transactionId) {
        return rowsToHold(transactionId == null ? null : activeTransactions.get(transactionId));
    }

    /**
     * What tells which tables' rows a statement of a transaction holds while it applies changes, or ends the
     * transaction: the tables the transaction's write set is applied to, the streams that record those tables'
     * changes and the streams the transaction's end moves on. It reaches more than those - and says so - where a
     * table was set aside for a transaction and where more is left to the transaction's end than rows, streams
     * over tables and one piece of work on a table it changed (see {@link Transaction#endsHoldingRows}).
     *
     * @param txn the transaction, or null
     * @return what tells the tables, asked by the transaction's thread while it shares the engine's data
     */
    public RowsToHold rowsToHold(final Transaction txn) {
        return new RowsToHold() {
            @Override
            public Set<RowsLocked> written() {
                if (txn == null || !heldSetAside.isEmpty() || !txn.endsHoldingRows()) {
                    return null;
                }
                final Set<RowsLocked> tables =
                    Collections.newSetFromMap(new IdentityHashMap<RowsLocked, Boolean>());
                for (final String table : txn.getWriteSet().appliedTables()) {
                    if (!storageEngine.hasTable(table)) {
                        continue;
                    }
                    tables.add(storageEngine.getTableStorage(table));
                    if (streamManager != null) {
                        // The streams the apply adds the table's changes to: the same walk it makes.
                        tables.addAll(streamManager.capturingStreams(table));
                    }
                }
                tables.addAll(txn.streamsToConsume());
                return tables;
            }

            @Override
            public Set<RowsLocked> readToCommit() {
                return new ForeignKeyCommitCheck(txn.getWriteSet(), catalog, storageEngine).tablesRead();
            }
        };
    }

    /**
     * What a read holds while it looks whether a stream is free and takes it: two transactions' reads, computed
     * beside each other, do not both find the stream free.
     *
     * @return the monitor
     */
    public Object streamLocking() {
        return streamLocking;
    }

    public Collection<Transaction> getActiveTransactions() {
        return activeTransactions.values();
    }

    /**
     * Whether a transaction of any session is open and has statements in the log: a checkpoint taken now would hold
     * what other sessions committed since, and those statements would replay over it at recovery.
     *
     * @return whether such a transaction is open
     */
    public boolean holdsLoggedStatements() {
        for (final Transaction open : activeTransactions.values()) {
            if (!open.getWalStatements().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The id of the transaction this thread's session holds, an aborted one it has not acknowledged included: a
     * front end keeps the id with the session and hands it back to {@link #setCurrentTransaction}.
     */
    public Long getCurrentTransactionId() {
        final Transaction txn = bound();
        return txn != null ? txn.getId() : null;
    }

    /** The transaction bound to this thread, an aborted one not yet acknowledged included, or null. */
    private Transaction bound() {
        final Transaction txn = currentTransaction.get();
        return txn != null ? txn : abortedCurrent.get();
    }

    /**
     * Notes that the transaction bound to this thread is an in-process connection's: the connection keeps it with
     * its session between two statements and binds it again for the next, on whichever thread that runs.
     */
    public void boundIsHeldByConnection() {
        final Transaction txn = bound();
        if (txn != null) {
            txn.setHeldByConnection();
        }
    }

    /**
     * Whether the transaction bound to this thread is one an in-process connection holds or held, left bound here by
     * that connection's last statement on the thread: another connection's statement must not run in it. A
     * transaction of this engine's alone is told so, whatever its number: every engine numbers its own from one.
     *
     * @return true where the thread is bound to a connection's transaction
     */
    public boolean isBoundHeldByConnection() {
        final Transaction txn = bound();
        return txn != null && txn.isHeldByConnection();
    }

}
