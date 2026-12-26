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

import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamRecord;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.SnapshotSequence;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.stream.StreamManager;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class Transaction {

    private static final Logger logger = LoggerFactory.getLogger(Transaction.class);

    private final long id;
    private TransactionState state;
    private final List<TransactionLog> logs;
    /** The records streams captured of this transaction's writes where DML applies at once (see StreamCaptures). */
    private final StreamCaptures captures = new StreamCaptures();
    /**
     * The tables this transaction wrote where DML applies at once, whose time-travel snapshot waits for its end: the
     * rows a statement left are a state of the table only once they are committed.
     */
    private final Set<TableStorage> unsnapshotted = new LinkedHashSet<>();
    /** How many records streams had captured when each named savepoint was made. */
    private final Map<String, Integer> savepointCaptures = new HashMap<>();
    private final TransactionWriteSet writeSet = new TransactionWriteSet();   // deferred-apply buffer (Phase 1)
    private final List<String> walStatements = new ArrayList<>();   // mutating SQL to log on commit (WAL)
    // The statements run inside this transaction, whose changes become visible when it commits.
    private final List<QueryHistory> statements = new ArrayList<>();
    /** Each statement that ran here under a savepoint, by identity, with its ordinal among them. */
    private final Map<QueryHistory, Long> ordinals = new IdentityHashMap<>();
    /** What each buffered statement called "now" — one per entry of walStatements, same order. */
    private final List<Instant> walInstants = new ArrayList<>();
    /** What each buffered statement ran under — one per entry of walStatements, same order. */
    private final List<WalStatementContext> walContexts = new ArrayList<>();

    /** What the transaction's statements left for its end, in the order they registered it. */
    private final List<TransactionOutcome> outcomes = new ArrayList<>();
    // CDC streams read by this txn's DML, each with the point its reads end at - the transaction's start - so commit
    // advances the stream to exactly that.
    private final Map<Stream, StreamReadScope> streamsToConsume = new LinkedHashMap<>();
    private final long startTime;
    /**
     * Where the transaction began among the snapshot numbers: its stream reads list the changes captured before it,
     * and its commit leaves each stream it consumed at this point (live-verified).
     */
    private final long startSequence;
    private final Map<String, Integer> savepoints;
    private final Catalog catalog;
    private final StorageEngine storageEngine;
    private final StreamManager streamManager;
    private boolean explicit;   // started by an explicit BEGIN → suspends statement-end autocommit
    /** Whether a statement of an autocommit session began the transaction, to end with that statement. */
    private boolean statementScoped;
    /** Whether an in-process connection holds the transaction as its session's; see {@link #isHeldByConnection}. */
    private volatile boolean heldByConnection;
    private boolean leftByFailure;
    /** The user whose SYSTEM$ABORT_TRANSACTION ended the transaction, or null while nobody has. */
    private volatile String abortedBy;
    private boolean begunInBlock;
    private int scope;
    private Transaction outer;
    /** SHOW TRANSACTIONS' name cell — live names an unnamed transaction with a fresh UUID, and a
     *  {@code BEGIN NAME <name>} replaces it with that name. */
    private String name = UUID.randomUUID().toString();
    /** Tables this txn's DML touched, and those its IMMEDIATE-apply writes wrote; the deferred path
     *  tracks the tables it writes in {@link TransactionWriteSet}. One {@code PARTITIONS} lock per
     *  table, released with the transaction (see {@link TableLock}). */
    private final Map<String, TableLock> tableLocks = new LinkedHashMap<>();
    /** How the statement running in it takes the engine's data alone, where it computes beside other sessions'. */
    private volatile OptimisticWriteGate computing;
    /**
     * The tables this transaction holds against other sessions' writers, for other sessions' threads to read while a
     * statement of this one computes and its write set moves (see {@link #claim}).
     */
    private final Set<String> claims = ConcurrentHashMap.newKeySet();
    /** Whether this transaction's IMMEDIATE-apply INSERTs into a table take its lock, by table upper-cased: decided
     *  at its first INSERT there, by whether the table held rows then. */
    private final Map<String, Boolean> insertLocks = new HashMap<>();

    /** The streams this transaction's reads hold against other sessions' reads, each with its lock (see StreamLock). */
    private final Map<Stream, StreamLock> streamLocks = new LinkedHashMap<>();

    /** The table a statement of this transaction waits for, by its storage name upper-cased, or null. */
    private volatile String waitingFor;
    /** Whether the lock that statement waits for is a stream's. */
    private volatile boolean waitingForStream;
    /** The transaction holding the lock a statement of this transaction waits for, or null (see TableLockWait). */
    private volatile Transaction waitingOn;
    /** When that statement began waiting ({@link System#nanoTime()}). */
    private volatile long waitingOnSince;

    /** The query ID of the statement that waits, which SHOW LOCKS and its refusal name. */
    private volatile String waitingQueryId;
    /** The number of the session that began the transaction — SHOW TRANSACTIONS' and SHOW LOCKS'
     *  session cell — or null for a transaction begun with no session context wired. */
    private volatile Long sessionNumber;

    /** The user whose session began the transaction, or null as the session's number is. */
    private volatile String user;

    public Transaction(final long id, final Catalog catalog, final StorageEngine storageEngine,
                       final StreamManager streamManager) {
        this.id = id;
        this.state = TransactionState.ACTIVE;
        this.logs = new ArrayList<>();
        this.startTime = System.currentTimeMillis();
        this.startSequence = SnapshotSequence.mark();
        this.savepoints = new HashMap<>();
        this.catalog = catalog;
        this.storageEngine = storageEngine;
        this.streamManager = streamManager;
    }

    public long getId() {
        return id;
    }

    /**
     * The transaction's one public id: the 19-digit number CURRENT_TRANSACTION() and LAST_TRANSACTION()
     * answer and SHOW TRANSACTIONS and SHOW LOCKS list — its start instant in epoch nanoseconds, with the
     * engine's counter in the low digits so two transactions begun in the same millisecond stay apart.
     * {@link #getId()} is the engine's internal counter and is never shown.
     *
     * @return the id every SQL surface prints
     */
    /** Record a statement that ran inside this transaction, so its commit can date the statement's changes. */
    public void addStatement(final QueryHistory statement) {
        statements.add(statement);
        noteOrdinal(statement);
    }

    /**
     * Note where a statement falls among this transaction's statements, whether it succeeded or failed: what a
     * time-travel read naming it, while the transaction is still open, reads the transaction's own changes up to
     * (see {@link TransactionWriteSet#overlayRowsAsOf}).
     *
     * @param statement the statement, as it ends
     */
    public void noteOrdinal(final QueryHistory statement) {
        final long ordinal = writeSet.activeOrdinal();
        if (ordinal >= 0 && !ordinals.containsKey(statement)) {
            ordinals.put(statement, Long.valueOf(ordinal));
        }
    }

    /**
     * Where a statement falls among this transaction's statements.
     *
     * @param statement a statement
     * @return its ordinal, or -1 when it did not run in this transaction or ran under no savepoint
     */
    public long ordinalOf(final QueryHistory statement) {
        final Long ordinal = statement == null ? null : ordinals.get(statement);
        return ordinal == null ? -1L : ordinal.longValue();
    }

    /**
     * The ordinal of the last of this transaction's statements that had ended by an instant.
     *
     * @param instant  the instant
     * @param strictly whether the statement must have ended before the instant rather than by it
     * @return the ordinal, or -1 when none had
     */
    public long lastOrdinalEndedBy(final LocalDateTime instant, final boolean strictly) {
        long last = -1L;
        for (final Map.Entry<QueryHistory, Long> noted : ordinals.entrySet()) {
            final LocalDateTime ended = noted.getKey().getEndTime();
            if (ended != null && (strictly ? ended.isBefore(instant) : !ended.isAfter(instant))) {
                last = Math.max(last, noted.getValue().longValue());
            }
        }
        return last;
    }

    /** The statements that ran inside this transaction, in the order they ran. */
    public List<QueryHistory> getStatements() {
        return statements;
    }

    public long getPublicId() {
        return startTime * 1_000_000L + id % 1_000_000L;
    }

    /** The number of the session that began this transaction, or null when none was known. */
    public Long getSessionNumber() {
        return sessionNumber;
    }

    /** Record the session that began this transaction. */
    public void setSessionNumber(final Long sessionNumber) {
        this.sessionNumber = sessionNumber;
    }

    /** The user whose session began this transaction, or null when none was known. */
    public String getUser() {
        return user;
    }

    /** Record the user whose session began this transaction. */
    public void setUser(final String user) {
        this.user = user;
    }

    public TransactionState getState() {
        return state;
    }

    public void setState(final TransactionState state) {
        this.state = state;
    }

    /** This transaction's deferred-apply write set (stays empty unless transaction.deferredApply is on). */
    public TransactionWriteSet getWriteSet() {
        return writeSet;
    }

    /**
     * Record a mutating statement to be written to the WAL (as part of this transaction) on commit,
     * together with the instant it called "now" — statements of one transaction get DIFFERENT
     * instants, so the log keeps one per statement rather than one per record — and what it ran under, or null
     * where nothing was noted.
     */
    public void logStatementForWal(final String sql, final Instant instant, final WalStatementContext context) {
        walStatements.add(sql);
        walInstants.add(instant);
        walContexts.add(context);
    }

    /** The mutating statements buffered for the WAL, in execution order (empty when the WAL is off). */
    public List<String> getWalStatements() {
        return walStatements;
    }

    /** The instants of {@link #getWalStatements}, in the same order. */
    public List<Instant> getWalInstants() {
        return walInstants;
    }

    /** What the statements of {@link #getWalStatements} ran under, in the same order. */
    public List<WalStatementContext> getWalContexts() {
        return walContexts;
    }

    /**
     * Register a stream read by a consuming DML in this txn; consumed on commit up to the point the read ended at
     * (see {@link StreamReadScope}), discarded on rollback. Every read of the stream in the transaction ends at the
     * same point, so a re-read replaces the scope with its equal.
     */
    public void registerStreamConsumption(final Stream stream, final StreamReadScope scope) {
        streamsToConsume.put(stream, scope);
    }

    /**
     * Begin a statement's savepoint ({@link TransactionWriteSet#beginStatementSavepoint}), the streams the
     * transaction's consuming reads registered so far noted beside it.
     *
     * @return the savepoint
     */
    public WriteSetSavepoint beginStatementSavepoint() {
        final WriteSetSavepoint savepoint = writeSet.beginStatementSavepoint();
        savepoint.noteStreamReads(new LinkedHashMap<>(streamsToConsume));
        savepoint.noteOutcomes(outcomes.size());
        savepoint.noteLogs(getLogCount());
        savepoint.noteCaptures(captures.size());
        return savepoint;
    }

    /**
     * Leaves work for the transaction's end: run when it commits, its writes applied, or undone when it rolls back
     * or the statement that registered it fails inside it.
     *
     * @param outcome the work
     */
    public void onOutcome(final TransactionOutcome outcome) {
        outcomes.add(outcome);
    }

    /**
     * Undo a failed statement ({@link TransactionWriteSet#rollbackToSavepoint}), the stream reads it registered
     * included: "the changes made by that failed statement are rolled back", and a stream advances at COMMIT only
     * for a statement that consumed it (live-verified: a failed INSERT … SELECT FROM a stream leaves the stream
     * whole after the transaction commits).
     *
     * @param savepoint what {@link #beginStatementSavepoint} returned for the statement
     */
    public void rollbackToSavepoint(final WriteSetSavepoint savepoint) {
        if (writeSet.rollbackToSavepoint(savepoint)) {
            if (savepoint.streamReadsBefore() != null) {
                streamsToConsume.clear();
                streamsToConsume.putAll(savepoint.streamReadsBefore());
            }
            if (savepoint.outcomesBefore() >= 0) {
                undoOutcomesFrom(savepoint.outcomesBefore());
            }
            if (savepoint.logsBefore() >= 0) {
                undoLogsFrom(savepoint.logsBefore());
            }
            if (savepoint.capturesBefore() >= 0) {
                undoCapturesFrom(savepoint.capturesBefore());
            }
        }
    }

    /**
     * Undoes the operations logged from an index on, the latest first, and forgets them: what a statement wrote in
     * the tables' storage where DML applies at once, the operations logged before it left as they are.
     */
    private synchronized void undoLogsFrom(final int first) {
        for (int i = logs.size() - 1; i >= first; i--) {
            undoOperation(logs.remove(i));
        }
    }

    /**
     * A stream captured a record of a row this transaction wrote where DML applies at once: undoing the statement
     * or the transaction takes it out of the stream again.
     *
     * @param stream the stream
     * @param record the record it captured
     */
    public void noteCaptured(final Stream stream, final StreamRecord record) {
        captures.add(stream, record);
    }

    /**
     * Takes the records streams captured from an index on out of them, with whatever the running statement counted
     * towards the version it would have written of the tables they read.
     */
    private void undoCapturesFrom(final int first) {
        if (captures.dropFrom(first) && streamManager != null) {
            streamManager.dropImmediateStatement();
        }
    }

    /**
     * Keeps tables a statement of this transaction wrote at once from being snapshotted until the transaction ends.
     *
     * @param tables the tables the statement wrote
     */
    public synchronized void holdSnapshots(final Set<TableStorage> tables) {
        unsnapshotted.addAll(tables);
    }

    /** Makes the tables whose snapshot waited due on this thread: the statement ending the transaction takes it. */
    private synchronized void releaseSnapshots() {
        if (!unsnapshotted.isEmpty()) {
            storageEngine.markDirtyAgain(unsnapshotted);
            unsnapshotted.clear();
        }
    }

    /** Undoes the outcomes registered from an index on, the latest first. */
    private void undoOutcomesFrom(final int first) {
        for (int i = outcomes.size() - 1; i >= first; i--) {
            outcomes.remove(i).rolledBack();
        }
    }

    /** True if started by an explicit BEGIN — statement-end autocommit is suspended until COMMIT/ROLLBACK. */
    public boolean isExplicit() {
        return explicit;
    }

    public void setExplicit(final boolean explicit) {
        this.explicit = explicit;
    }

    /**
     * Whether the statement that began this transaction computes its changes beside other sessions' statements (see
     * {@link OptimisticWrite}): its thread writes what the transaction holds while those statements run, so none of
     * them reads it. Once the statement holds the engine's data alone - to commit, or to wait for a lock - it is
     * read as any other.
     *
     * @return whether another session's statement must leave the transaction unread
     */
    public boolean isComputedBeside() {
        final OptimisticWriteGate gate = computing;
        return gate != null && !gate.isExclusive();
    }

    void setComputing(final OptimisticWriteGate gate) {
        this.computing = gate;
    }

    /**
     * Whether ending this transaction touches nothing but tables' rows: it holds buffered changes and no more - no
     * stream to consume but a table's, nothing a statement left to do at its end (a load's files, a TRUNCATE's history), no
     * operation applied at once. Such a transaction commits holding the engine's data alone, beside the statements
     * other sessions compute; any other is ended by a request that holds the engine alone.
     *
     * @return whether a COMMIT or a ROLLBACK only applies or drops rows
     */
    public synchronized boolean holdsRowsOnly() {
        return outcomes.isEmpty() && consumesTableStreamsOnly() && logs.isEmpty() && outer == null;
    }

    /**
     * Whether ending this transaction touches nothing but rows of the tables it changed, the streams over tables it
     * read, and at most one piece of work that belongs to one of those tables (see {@link RowsHeldOutcome}): such a
     * transaction is ended by a request that holds those tables' rows and streams and no more of the data.
     *
     * @return whether a COMMIT or a ROLLBACK reaches nothing but what the transaction changed
     */
    public synchronized boolean endsHoldingRows() {
        if (outcomes.size() > 1 || outcomes.size() == 1 && !(outcomes.get(0) instanceof RowsHeldOutcome)) {
            return false;
        }
        return consumesTableStreamsOnly() && logs.isEmpty() && outer == null;
    }

    /**
     * Whether ending this transaction touches nothing but tables' rows and streams' records: it holds buffered
     * changes, streams to consume - over a table or not - versions to write into streams and a table's load
     * history to forget (see {@link DataHeldOutcome}), and no more. A
     * statement that reads a stream's records or its place either holds the engine's data or looks afterwards
     * whether they moved, so such a transaction is ended holding the data alone on an engine that keeps no
     * write-ahead log; a load's files, a TRUNCATE's history and an operation applied at once still take the engine.
     *
     * @return whether a COMMIT or a ROLLBACK only applies or drops rows and streams' records
     */
    public synchronized boolean endsOverRowsAndStreams() {
        for (final TransactionOutcome outcome : outcomes) {
            if (!(outcome instanceof DataHeldOutcome)) {
                return false;
            }
        }
        return logs.isEmpty() && outer == null;
    }

    /**
     * Whether every stream the transaction's COMMIT moves on is one over a table: its offset moves in one step, with
     * its count of changes, so a statement reading the stream beside the COMMIT finds it changed and runs again.
     */
    private boolean consumesTableStreamsOnly() {
        for (final Stream stream : streamsToConsume.keySet()) {
            if (stream.getSourceType() != StreamSourceType.TABLE) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether another session's statement finds a table held by this transaction, read from a thread that does not
     * hold the engine alone. While a statement of this transaction computes beside other sessions' its write set is
     * its own thread's, so only what it has claimed counts: every table an earlier statement wrote (see
     * {@link #claimWritten}) and every table a statement claimed once it held the engine's data (see {@link #claim}).
     * Otherwise what it has written counts too, read while the caller holds the rows of the table alone: no
     * statement of this transaction begins to compute meanwhile (see {@link #claimWritten}), and none that changed
     * the table ends the transaction. A transaction that never noted the table is not read at all.
     *
     * @param fullyQualifiedName the table's storage name
     * @param settled            whether the caller holds the engine's data alone
     * @return whether the transaction holds the table
     */
    public boolean holds(final String fullyQualifiedName, final boolean settled) {
        if (claims.contains(fullyQualifiedName.toUpperCase(Locale.ROOT))) {
            return true;
        }
        if (!settled || !writeSet.concerns(fullyQualifiedName)) {
            return false;
        }
        synchronized (this) {
            return !isComputedBeside() && hasWritten(fullyQualifiedName);
        }
    }

    /**
     * The streams this transaction's COMMIT moves on: the ones its DML statements read.
     *
     * @return the streams, read by the transaction's own thread
     */
    public Set<Stream> streamsToConsume() {
        return streamsToConsume.keySet();
    }

    /**
     * Claims every table the transaction has written so far, as a statement of it begins to compute beside other
     * sessions': from here on those sessions read the claims, not the write set. Called by the transaction's own
     * thread while it shares the engine's data, so at no moment another statement settles.
     *
     * @param gate how the statement takes the engine's data alone
     */
    public synchronized void claimWritten(final OptimisticWriteGate gate) {
        // Under the transaction's monitor: a statement of another session that reads the write set (see holds)
        // has read it by the time this one's begins to change it.
        for (final String written : writeSet.changedTables()) {
            claims.add(written.toUpperCase(Locale.ROOT));
        }
        computing = gate;
    }

    /**
     * Claims a table a statement of this transaction has changed, once the statement holds the engine's data alone
     * and has found the table held by no other transaction.
     *
     * @param fullyQualifiedName the table's storage name
     */
    public void claim(final String fullyQualifiedName) {
        writeSet.concern(fullyQualifiedName);
        claims.add(fullyQualifiedName.toUpperCase(Locale.ROOT));
    }

    /**
     * Moves the claims on tables whose storage moved to another key, as the write set's changes move (see
     * {@link TransactionManager#tablesMoved}): the transaction holds the table it wrote, never one that took its
     * name since. Called by a request that holds the engine alone.
     *
     * @param moved the old storage name of each moved table, mapped to its new one
     */
    void retargetClaims(final Map<String, String> moved) {
        for (final Map.Entry<String, String> entry : moved.entrySet()) {
            if (claims.remove(entry.getKey().toUpperCase(Locale.ROOT))) {
                claims.add(entry.getValue().toUpperCase(Locale.ROOT));
            }
        }
    }

    /**
     * Lets go of the claim on a table whose buffered changes the transaction dropped with the table itself.
     *
     * @param fullyQualifiedName the table's storage name
     */
    void dropClaim(final String fullyQualifiedName) {
        claims.remove(fullyQualifiedName.toUpperCase(Locale.ROOT));
    }

    /**
     * Lets go of the tables the transaction no longer holds a change for, in its write set and in its claims: a
     * statement that found one of them held by another session, or computed over rows that moved, was undone and
     * runs again. Called by the transaction's own thread.
     */
    public void dropUnwrittenClaims() {
        writeSet.forgetEmptyTables();
        final Set<String> written = new HashSet<String>();
        for (final String table : writeSet.changedTables()) {
            written.add(table.toUpperCase(Locale.ROOT));
        }
        claims.retainAll(written);
    }

    /**
     * Whether the transaction outlives the statement that began it: one an explicit BEGIN opened, or the implicit one a
     * session with AUTOCOMMIT off holds open until its COMMIT or ROLLBACK. Such a transaction holds the locks it takes.
     *
     * @return whether the transaction lasts past its statement
     */
    public boolean isLasting() {
        return explicit || !statementScoped;
    }

    /** Marks the transaction as the empty one a statement that failed over its rows left open. */
    void setLeftByFailure(final boolean leftByFailure) {
        this.leftByFailure = leftByFailure;
    }

    /** Notes that the statement that left this transaction open has ended: what fails from here on is another. */
    public void endFailure() {
        leftByFailure = false;
    }

    /** Whether a failed statement left this transaction open, holding nothing of the statement's. */
    public boolean isLeftByFailure() {
        return leftByFailure;
    }

    /**
     * Whether the transaction ends with the statement that began it: one a statement of an autocommit session
     * began, which no BEGIN has made explicit since.
     */
    public boolean isStatementScoped() {
        return statementScoped && !explicit;
    }

    public void setStatementScoped(final boolean statementScoped) {
        this.statementScoped = statementScoped;
    }

    /**
     * Whether an in-process connection holds the transaction as its session's: the connection binds it to whichever
     * thread runs its next statement, so a thread it was left bound to does not go on with it for anyone else. It
     * stays so once the transaction has ended, a thread may still be bound to it then.
     *
     * @return whether a connection holds it, or held it
     */
    public boolean isHeldByConnection() {
        return heldByConnection;
    }

    /** Notes that an in-process connection holds the transaction as its session's. */
    public void setHeldByConnection() {
        this.heldByConnection = true;
    }

    /** The user whose SYSTEM$ABORT_TRANSACTION ended the transaction, or null while nobody has. */
    public String getAbortedBy() {
        return abortedBy;
    }

    public void setAbortedBy(final String abortedBy) {
        this.abortedBy = abortedBy;
    }

    /**
     * Whether a Snowflake Scripting block or a procedure began the transaction: it is then that block's to end, and
     * one ended from inside the block leaves nothing for the session to acknowledge.
     */
    public boolean isBegunInBlock() {
        return begunInBlock;
    }

    public void setBegunInBlock(final boolean begunInBlock) {
        this.begunInBlock = begunInBlock;
    }

    /**
     * The scope whose BEGIN made the transaction explicit, as {@link TransactionManager#enterScope} counts them:
     * 0 for a statement of the session's own, one more inside each block statement, procedure body and text that
     * is a block. It is that scope's to end.
     */
    public int getScope() {
        return scope;
    }

    public void setScope(final int scope) {
        this.scope = scope;
    }

    /**
     * The transaction of an enclosing scope this one was begun beside: it waits, untouched, until this one ends,
     * and is the session's again then. Null for a transaction begun with none open.
     */
    public Transaction getOuter() {
        return outer;
    }

    public void setOuter(final Transaction outer) {
        this.outer = outer;
    }

    public synchronized void logInsert(final String tableName, final int rowIndex, final long rowId,
                                       final Row row) {
        writeSet.concern(tableName);
        logs.add(new InsertLog(tableName, rowIndex, rowId, row));
        // An INSERT takes the table's lock where the table holds rows, and none on an empty one (live-verified).
        final String key = tableName.toUpperCase(Locale.ROOT);
        Boolean locks = insertLocks.get(key);
        if (locks == null) {
            locks = Boolean.valueOf(rowIndex > 0);
            insertLocks.put(key, locks);
        }
        if (locks.booleanValue()) {
            recordTableWrite(tableName);
        }
    }

    public synchronized void logUpdate(final String tableName, final int rowIndex, final long rowId,
                                       final Row oldRow, final Row newRow) {
        writeSet.concern(tableName);
        logs.add(new UpdateLog(tableName, rowIndex, rowId, oldRow, newRow));
        recordTableWrite(tableName);
    }

    public synchronized void logDelete(final String tableName, final int rowIndex, final long rowId,
                                       final Row row) {
        writeSet.concern(tableName);
        logs.add(new DeleteLog(tableName, rowIndex, rowId, row));
        recordTableWrite(tableName);
    }

    /** The transaction's name, as SHOW TRANSACTIONS reports it: the one BEGIN NAME gave it, or the
     *  system-generated UUID when it was opened without one. */
    public String getName() {
        return name;
    }

    /** Name this transaction — {@code BEGIN NAME <name>} / {@code START TRANSACTION NAME <name>}. */
    public void setName(final String name) {
        this.name = name;
    }

    /**
     * Whether this transaction has written a row of a table — inserted, changed or removed one — and so holds the
     * table against other sessions' writers (see {@link TableLockGate}). Read by the transaction's own session, or
     * under the engine's lock.
     *
     * @param fullyQualifiedName the table's storage name
     * @return whether the transaction has written the table
     */
    /**
     * Whether the transaction has noted anything for a table: a change, a lock, a claim. Safe to ask from another
     * session's thread, which looks at nothing else of a transaction that answers false - that transaction may be
     * writing its own changes at that moment.
     *
     * @param fullyQualifiedName the table's storage name
     * @return false when the transaction holds nothing of the table
     */
    public boolean concerns(final String fullyQualifiedName) {
        return writeSet.concerns(fullyQualifiedName);
    }

    public synchronized boolean hasWritten(final String fullyQualifiedName) {
        for (final String changed : writeSet.changedTables()) {
            if (changed.equalsIgnoreCase(fullyQualifiedName)) {
                return true;
            }
        }
        for (final TransactionLog log : logs) {
            if (fullyQualifiedName.equalsIgnoreCase(log.getTableName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The statement a lock refusal names as holding a table: the latest of this transaction's statements that
     * changed a row of it (live-verified).
     *
     * @param fullyQualifiedName the table's storage name
     * @return the statement's query ID
     */
    public synchronized String lockQueryId(final String fullyQualifiedName) {
        final TableLock lock = getAllTableLocks().get(fullyQualifiedName.toUpperCase(Locale.ROOT));
        return lock != null ? lock.getQueryId() : UUID.randomUUID().toString();
    }

    /**
     * A statement of this transaction waits for another transaction's lock on a table: SHOW LOCKS lists the lock as
     * WAITING, with the statement's query ID, until the statement takes the lock or gives up (live-verified).
     *
     * @param fullyQualifiedName the table's storage name
     * @param queryId            the waiting statement's query ID
     */
    public void beginWaiting(final String fullyQualifiedName, final String queryId) {
        beginWaiting(fullyQualifiedName, queryId, false);
    }

    /**
     * A statement of this transaction waits for another transaction's lock on a table or a stream.
     *
     * @param resource the table's storage name or the stream's full name
     * @param queryId  the waiting statement's query ID
     * @param stream   whether the lock is a stream's
     */
    public void beginWaiting(final String resource, final String queryId, final boolean stream) {
        waitingQueryId = queryId;
        waitingForStream = stream;
        waitingFor = resource.toUpperCase(Locale.ROOT);
    }

    /**
     * The transaction a statement of this transaction waits for, and since when: an edge of the graph a deadlock is
     * found in (see TableLockWait).
     *
     * @param holder the transaction holding the lock
     * @param since  when the wait began ({@link System#nanoTime()})
     */
    void waitOn(final Transaction holder, final long since) {
        waitingOnSince = since;
        waitingOn = holder;
    }

    /** The transaction holding the lock a statement of this transaction waits for, or null when none waits. */
    Transaction getWaitingOn() {
        return waitingOn;
    }

    /** When the statement of this transaction that waits began waiting ({@link System#nanoTime()}). */
    long getWaitingOnSince() {
        return waitingOnSince;
    }

    /** The waiting statement took its lock or gave up. */
    public void endWaiting() {
        waitingOn = null;
        waitingFor = null;
        waitingQueryId = null;
        waitingForStream = false;
    }

    /** Whether the lock a statement of this transaction waits for is a stream's. */
    public boolean isWaitingForStream() {
        return waitingForStream;
    }

    /**
     * Takes the lock on a stream this transaction reads, unless it holds it already: the first read names it.
     *
     * @param stream   the stream
     * @param resource its full name, as SHOW LOCKS lists it
     */
    public synchronized void lockStream(final Stream stream, final String resource) {
        if (!streamLocks.containsKey(stream)) {
            streamLocks.put(stream, new StreamLock(resource, System.currentTimeMillis(), runningStatementId()));
        }
    }

    /**
     * Whether this transaction holds a stream's lock.
     *
     * @param stream the stream
     * @return whether a read of this transaction took it
     */
    public synchronized boolean holdsStreamLock(final Stream stream) {
        return streamLocks.containsKey(stream);
    }

    /**
     * The statement a lock refusal names as holding a stream: the one that first read it.
     *
     * @param stream the stream
     * @return the statement's query ID
     */
    public synchronized String streamLockQueryId(final Stream stream) {
        final StreamLock lock = streamLocks.get(stream);
        return lock != null ? lock.getQueryId() : UUID.randomUUID().toString();
    }

    /** Every stream lock this transaction holds, in the order its reads took them. */
    public synchronized List<StreamLock> getStreamLocks() {
        return new ArrayList<>(streamLocks.values());
    }

    /** The table a statement of this transaction waits for, upper-cased, or null when none waits. */
    public String getWaitingFor() {
        return waitingFor;
    }

    /** The query ID of the statement that waits, or null when none waits. */
    public String getWaitingQueryId() {
        return waitingQueryId;
    }

    /**
     * Register the PARTITIONS lock a DML statement takes on a table whether or not it changes a row: the first
     * touch wins the cell, named by the statement that touched it.
     *
     * @param tableName the table's storage name
     */
    public synchronized void recordTableTouch(final String tableName) {
        writeSet.concern(tableName);
        final String key = tableName.toUpperCase(Locale.ROOT);
        if (!tableLocks.containsKey(key)) {
            tableLocks.put(key, new TableLock(System.currentTimeMillis(), runningStatementId()));
        }
    }

    /**
     * Register the lock an immediate-apply write of a row takes on a table: acquired at the table's first touch, and
     * named by the latest statement that changed a row of it.
     */
    private synchronized void recordTableWrite(final String tableName) {
        writeSet.concern(tableName);
        final String key = tableName.toUpperCase(Locale.ROOT);
        final TableLock held = tableLocks.get(key);
        final String writer = StatementCancellation.runningQueryId();
        if (held == null) {
            tableLocks.put(key, new TableLock(System.currentTimeMillis(), writer != null ? writer
                : UUID.randomUUID().toString()));
        } else if (writer != null && !writer.equals(held.getQueryId())) {
            tableLocks.put(key, new TableLock(held.getAcquiredOn(), writer));
        }
    }

    /** The query ID of the statement running now, or a fresh one for a statement that runs under none. */
    private static String runningStatementId() {
        final String running = StatementCancellation.runningQueryId();
        return running != null ? running : UUID.randomUUID().toString();
    }

    /**
     * Moves the locks this transaction records by table to the tables' new storage names, as its write set's move
     * (see {@link TransactionManager#tablesMoved}): a table renamed, replaced or dropped under it keeps one lock.
     *
     * @param moved the old storage name of each moved table, mapped to its new one
     */
    synchronized void retargetTableLocks(final Map<String, String> moved) {
        final Map<String, String> upper = MovedTables.upperCased(moved);
        MovedTables.rekey(tableLocks, upper);
        MovedTables.rekey(insertLocks, upper);
    }

    /**
     * Moves the operations this transaction logged where DML applies at once ({@code transaction.deferredApply=false})
     * to the tables' new storage names, as its write set's move (see {@link TransactionManager#tablesMoved}): a
     * ROLLBACK, or a failed statement's rollback, undoes them in the storage they wrote, never in a table that took
     * the name since.
     *
     * @param moved the old storage name of each moved table, mapped to its new one
     */
    synchronized void retargetLogs(final Map<String, String> moved) {
        for (final TransactionLog log : logs) {
            for (final Map.Entry<String, String> entry : moved.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(log.getTableName())) {
                    log.moveTo(entry.getValue());
                    break;
                }
            }
        }
    }

    /**
     * Every table lock this transaction holds, whichever apply path recorded it: a lock both recorded is acquired
     * at the earlier touch and named by the statement the write set names, the latest that changed a row.
     */
    public synchronized Map<String, TableLock> getAllTableLocks() {
        if (writeSet.getTableLocks().isEmpty()) {
            return new LinkedHashMap<>(tableLocks);
        }
        final Map<String, TableLock> merged = new LinkedHashMap<>(tableLocks);
        for (final Map.Entry<String, TableLock> written : writeSet.getTableLocks().entrySet()) {
            final TableLock touched = merged.get(written.getKey());
            merged.put(written.getKey(), touched == null ? written.getValue() : new TableLock(
                Math.min(touched.getAcquiredOn(), written.getValue().getAcquiredOn()),
                written.getValue().getQueryId()));
        }
        return merged;
    }

    /**
     * Refuses the COMMIT where a table cannot take a change buffered for it (see
     * {@link TransactionWriteSet#requireApplicable}), or where a hybrid table's row would name a parent row that is
     * not there (see {@link ForeignKeyCommitCheck}), before the log keeps it and before anything is written. Where
     * DML applies at once the rows are written already, and the same keys are judged from the operations logged (see
     * {@link LoggedForeignKeyCommitCheck}): a COMMIT refused there takes them back as a ROLLBACK does.
     *
     * @param transactions the engine's transactions, which tell what the other open ones wrote
     */
    void requireApplicable(final TransactionManager transactions) {
        if (!writeSet.isEmpty()) {
            writeSet.requireApplicable(storageEngine);
            new ForeignKeyCommitCheck(writeSet, catalog, storageEngine).requireHeld();
        } else {
            final List<TransactionLog> logged;
            synchronized (this) {
                logged = new ArrayList<>(logs);
            }
            if (!logged.isEmpty()) {
                new LoggedForeignKeyCommitCheck(logged, catalog, storageEngine, transactions).requireHeld();
            }
        }
    }

    /**
     * Whether this transaction logged a write to a table that applied at once: rows other transactions must not
     * count as committed.
     *
     * @param fullyQualifiedName the table's storage name
     * @return whether an operation on it is logged
     */
    synchronized boolean loggedWritesTo(final String fullyQualifiedName) {
        for (final TransactionLog log : logs) {
            if (log.getTableName().equals(fullyQualifiedName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Takes this transaction's logged writes to a table back out of a copy of the table's rows, the latest first:
     * the rows as they stand without them.
     *
     * @param fullyQualifiedName the table's storage name
     * @param rows               the table's rows by identity, changed in place
     */
    synchronized void takeLoggedWritesFrom(final String fullyQualifiedName, final Map<Long, Row> rows) {
        for (int i = logs.size() - 1; i >= 0; i--) {
            final TransactionLog log = logs.get(i);
            if (!log.getTableName().equals(fullyQualifiedName)) {
                continue;
            }
            if (log instanceof InsertLog) {
                rows.remove(Long.valueOf(((InsertLog) log).getRowId()));
            } else if (log instanceof UpdateLog) {
                final Long id = Long.valueOf(((UpdateLog) log).getRowId());
                if (rows.containsKey(id)) {
                    rows.put(id, ((UpdateLog) log).getOldRow());
                }
            } else if (log instanceof DeleteLog) {
                rows.put(Long.valueOf(((DeleteLog) log).getRowId()), ((DeleteLog) log).getRow());
            }
        }
    }

    /**
     * Commits: the buffered writes flush to storage, the streams capture them, the work the statements left for the
     * end is done, and the streams they read move on. Either all of it happens or, where a step fails, what was
     * written is taken back and the transaction rolls back; no reader keeps anything it read of the tables meanwhile.
     */
    public void commit() {
        // Deferred-apply path: flush buffered writes to storage now (atomically), emit stream CDC at
        // apply time, then snapshot for time travel — so committed state (not per-DML state) is what
        // streams and time-travel observe. The immediate path leaves the write set empty (nothing here).
        // A DML statement that changed no row still writes the version a stream's backlog lists.
        AppliedWriteSet applied = null;
        try {
            if (!writeSet.isEmpty() || writeSet.notesStatements()) {
                applied = writeSet.apply(storageEngine, streamManager);
            }
            while (!outcomes.isEmpty()) {
                // Off the list once done: a later one that fails leaves the ones still on it to be rolled back.
                outcomes.get(0).committed();
                outcomes.remove(0);
            }
        } catch (final RuntimeException | Error notApplied) {
            try {
                if (applied != null) {
                    applied.undo();
                }
                // What the statements left for the transaction's end is taken back as a rollback takes it: a load's
                // files are not recorded as loaded, and a TRUNCATE keeps the history.
                rollback();
            } catch (final RuntimeException notRolledBack) {
                notApplied.addSuppressed(notRolledBack);
            } finally {
                if (applied != null) {
                    applied.end();
                }
            }
            throw notApplied;
        }
        // The transaction is committed from here on: its rows stand, and what is left to do cannot take them back.
        try {
            // A stream used as a source in a committed DML advances its offset on commit to the transaction's start:
            // the changes committed since, the transaction's own among them, stay unconsumed (live-verified).
            for (final Map.Entry<Stream, StreamReadScope> entry : streamsToConsume.entrySet()) {
                entry.getKey().consumeTo(entry.getValue().getCut(), entry.getValue().getSequence());
            }
            streamsToConsume.clear();
            releaseSnapshots();
            if (applied != null) {
                storageEngine.snapshotDirtyTables();
            }
        } catch (final RuntimeException | Error afterwards) {
            // The tables written stay due their time-travel point, which the next statement's end takes.
            logger.error("A committed transaction could not be completed", afterwards);
        } finally {
            if (applied != null) {
                applied.end();
            }
        }
        ended();
    }

    /** Empties the transaction as it ends, at no moment another session's statement reads it (see holds). */
    private synchronized void ended() {
        logs.clear();
        captures.clear();
        writeSet.clear();
        savepoints.clear();
        savepointCaptures.clear();
        unsnapshotted.clear();
        tableLocks.clear();
        insertLocks.clear();
    }

    public synchronized void rollback() {
        if (!isLasting() && writeSet.notesStatements()) {
            // A statement's own transaction is rolled back where the statement failed, at its commit too: no DML
            // statement ran against the tables it wrote, so LAST_ALTERED stays where it was before the statement.
            writeSet.forgetStatementsRan(storageEngine, StatementClock.commitInstant());
        }
        if (writeSet.isEmpty()) {
            // Legacy immediate-apply path: undo each logged operation in reverse.
            for (int i = logs.size() - 1; i >= 0; i--) {
                undoOperation(logs.get(i));
            }
            undoCapturesFrom(0);
            releaseSnapshots();
        }
        // Deferred-apply path: nothing was written to storage, so discarding the write set IS the
        // rollback (the clear below). Streams read by this txn's DML are NOT consumed on rollback.
        streamsToConsume.clear();
        undoOutcomesFrom(0);
        ended();
    }

    public long getStartTime() {
        return startTime;
    }

    /** @return the snapshot number the transaction drew when it began (see {@link #startSequence}) */
    public long getStartSequence() {
        return startSequence;
    }

    public synchronized int getLogCount() {
        return logs.size();
    }

    public synchronized void createSavepoint(final String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("Savepoint name cannot be null or empty");
        }
        // Store the current log size as the savepoint
        savepoints.put(name, logs.size());
        savepointCaptures.put(name, Integer.valueOf(captures.size()));
    }

    public synchronized void rollbackToSavepoint(final String name) {
        final Integer logIndex = savepoints.get(name);
        if (logIndex == null) {
            throw new RuntimeException("Savepoint not found: " + name);
        }

        // Undo all changes after the savepoint (in reverse order)
        for (int i = logs.size() - 1; i >= logIndex; i--) {
            final TransactionLog log = logs.get(i);
            undoOperation(log);
        }

        // Remove all logs after the savepoint
        while (logs.size() > logIndex) {
            logs.remove(logs.size() - 1);
        }
        final Integer captured = savepointCaptures.get(name);
        if (captured != null) {
            undoCapturesFrom(captured.intValue());
        }

        // Remove savepoints created AFTER this one (not including this one)
        final List<String> toRemove = new ArrayList<>();
        for (final Map.Entry<String, Integer> entry : savepoints.entrySet()) {
            if (entry.getValue() > logIndex) {
                toRemove.add(entry.getKey());
            }
        }
        for (final String sp : toRemove) {
            savepoints.remove(sp);
        }
    }

    private void undoOperation(final TransactionLog log) {
        if (log instanceof InsertLog) {
            // Undo INSERT: delete the row, by its identity - another session may have written or deleted rows since,
            // and the place this one was stored at may be that session's row's.
            final InsertLog insertLog = (InsertLog) log;
            try {
                final TableStorage storage = storageEngine.getTableStorage(insertLog.getTableName());
                final int rowIndex = storage.positionOf(insertLog.getRowId(), insertLog.getRowIndex());
                if (rowIndex >= 0) {
                    storage.delete(rowIndex);
                }
            } catch (final Exception e) {
                // Continue undoing the remaining operations, but log it — a rollback-undo failure can
                // leave inconsistent state and must not be silently swallowed.
                logger.warn("Error undoing a logged operation during rollback: {}", e.getMessage(), e);
            }
        } else if (log instanceof UpdateLog) {
            // Undo UPDATE: restore the old row
            final UpdateLog updateLog = (UpdateLog) log;
            try {
                final TableStorage storage = storageEngine.getTableStorage(updateLog.getTableName());
                final int rowIndex = storage.positionOf(updateLog.getRowId(), updateLog.getRowIndex());
                if (rowIndex >= 0) {
                    storage.update(rowIndex, updateLog.getOldRow());
                }
            } catch (final Exception e) {
                // Continue undoing the remaining operations, but log it — a rollback-undo failure can
                // leave inconsistent state and must not be silently swallowed.
                logger.warn("Error undoing a logged operation during rollback: {}", e.getMessage(), e);
            }
        } else if (log instanceof DeleteLog) {
            // Undo DELETE: store the row again under the identity it had, which the changes made to it before the
            // delete are undone by; it stands last.
            final DeleteLog deleteLog = (DeleteLog) log;
            try {
                final TableStorage storage = storageEngine.getTableStorage(deleteLog.getTableName());
                storage.insertRestored(deleteLog.getRow(), deleteLog.getRowId());
            } catch (final Exception e) {
                // Continue undoing the remaining operations, but log it — a rollback-undo failure can
                // leave inconsistent state and must not be silently swallowed.
                logger.warn("Error undoing a logged operation during rollback: {}", e.getMessage(), e);
            }
        }
    }

    public void releaseSavepoint(final String name) {
        final Integer logIndex = savepoints.get(name);
        if (logIndex == null) {
            throw new RuntimeException("Savepoint not found: " + name);
        }

        // Remove this savepoint and all savepoints created after it
        final List<String> toRemove = new ArrayList<>();
        for (final Map.Entry<String, Integer> entry : savepoints.entrySet()) {
            if (entry.getValue() >= logIndex) {
                toRemove.add(entry.getKey());
            }
        }
        for (final String sp : toRemove) {
            savepoints.remove(sp);
        }
    }
}
