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

import dev.frostlake.executor.CatalogReadings;
import dev.frostlake.executor.DatabaseLocalStatements;
import dev.frostlake.executor.DeferredWaits;
import dev.frostlake.executor.LoneRefreshRequest;
import dev.frostlake.executor.ParallelDmlRequest;
import dev.frostlake.executor.ParallelReadRequest;
import dev.frostlake.executor.ReadOnlyBodies;
import dev.frostlake.executor.ReadOnlyRequest;
import dev.frostlake.executor.RequestQueryCancels;
import dev.frostlake.executor.RequestSessionAborts;
import dev.frostlake.executor.ScriptedStatements;
import dev.frostlake.executor.SessionOnlyRequest;
import dev.frostlake.executor.StatementsHoldingRows;
import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.security.SessionContext;
import dev.frostlake.security.SessionSettings;
import dev.frostlake.storage.RowsLocked;
import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.OptimisticReadGate;
import dev.frostlake.transaction.ScriptedLocks;
import dev.frostlake.transaction.SharedRefresh;
import dev.frostlake.transaction.SharedRefreshHolds;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * What the clients of one engine hold of it while their requests run, whichever way they reach it - a session over
 * HTTP, a Snowflake driver's session, an in-process connection: one pair of locks for the engine, so that a request
 * of one kind and a request of another run beside each other exactly as two of one kind do.
 *
 * <p>The engine's lock is shared by requests that leave the catalog as it is and taken alone by one that may change
 * anything. The data's lock holds the tables' rows still: a request that only reads shares it for as long as it
 * runs, and a statement that computed its changes beside others takes it alone to apply them (see
 * {@code OptimisticWrite}). It is taken after the engine's lock, never before it, and by nothing that holds the
 * engine alone, which needs no more. What a request holds is decided from its text and from the bodies its names
 * reach, before any of it runs (see {@link #run}).
 */
public final class EngineAccess {

    /** How long a scheduled run that waited for a lock asks for the engine at a time (see scheduledRunRelease). */
    private static final long SCHEDULED_RUN_ASK_MILLIS = 10L;
    /** How long apart work that stands behind the waiting requests looks whether they have the engine. */
    private static final long STAND_BEHIND_LOOK_NANOS = 200_000L;

    private final DatabaseEngine engine;
    private final EngineLock engineLock = new EngineLock();
    private final ReentrantReadWriteLock allData = new ReentrantReadWriteLock();
    private final EngineDataLock dataLock;
    /** What requests have read of the catalog to judge statements, kept while no request runs alone. */
    private final CatalogReadings readings = new CatalogReadings(engineLock);
    /**
     * A lock for each database, by folded name, beside the engine's: a request shares the databases it reads, and
     * a statement that changes one database alone takes that one and shares the engine (see
     * {@link EngineDatabaseHolds}). Taken after the engine's lock; by nothing that holds the engine alone.
     */
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> databaseLocks =
        new ConcurrentHashMap<String, ReentrantReadWriteLock>();
    /** What the request running on a thread holds of the databases. */
    private final ThreadLocal<EngineDatabaseHolds> databaseHolds = new ThreadLocal<EngineDatabaseHolds>();
    /** What a look the engine takes on a thread of its own displaced of the databases a thread reads (see run). */
    private final ThreadLocal<DatabaseReader> lookingDisplaced = new ThreadLocal<DatabaseReader>();
    /** Whether sessions compute their statements beside each other (see {@code OptimisticWrite}). */
    private final boolean parallelWrites;

    /**
     * @param engine        the engine
     * @param guardsCallers whether a statement sent to the engine itself, by a caller that holds nothing of it,
     *                      takes the engine alone: so on an engine in-process clients reach beside these locks
     */
    EngineAccess(final DatabaseEngine engine, final boolean guardsCallers) {
        this.engine = engine;
        this.parallelWrites = engine.getConfig().isParallelWrites();
        // A statement holds the rows of single databases only where nothing is done as it ends that needs all of
        // the data: an engine that logs or keeps a snapshot may take a checkpoint there.
        this.dataLock = new EngineDataLock(allData, parallelWrites && !engine.getConfig().isWalEnabled()
            && !engine.getConfig().isPersistenceEnabled());
        // What the engine runs on a thread of its own - a scheduled task run, an alert's evaluation, a dynamic
        // table's refresh, a checkpoint - runs alone as a request that writes does, rather than beside one.
        engine.setExclusiveLock(new ExclusiveEngineLock() {
            @Override
            public boolean acquire() {
                if (engineLock.getReadHoldCount() > 0 && !engineLock.isWriteLockedByCurrentThread()) {
                    // A request that shares the lock cannot take it alone; it runs on under what it holds.
                    return false;
                }
                lockAlone();
                return true;
            }

            @Override
            public void release() {
                engineLock.writeLock().unlock();
            }

            @Override
            public boolean acquireShared() {
                if (engineLock.isWriteLockedByCurrentThread() || engineLock.getReadHoldCount() > 0) {
                    return false;
                }
                lockShared();
                if (parallelWrites) {
                    // It reads as a request does: each database it reaches is shared until it lets go.
                    final EngineDatabaseHolds databases = new EngineDatabaseHolds(engineLock, dataLock, databaseLocks);
                    lookingDisplaced.set(DatabaseReads.bind(databases));
                    databaseHolds.set(databases);
                }
                return true;
            }

            @Override
            public void releaseShared() {
                final EngineDatabaseHolds databases = databaseHolds.get();
                if (databases != null) {
                    databaseHolds.remove();
                    DatabaseReads.restore(lookingDisplaced.get());
                    lookingDisplaced.remove();
                    databases.releaseAll();
                }
                unlockShared();
            }

            @Override
            public boolean keepsStill() {
                return engineLock.isWriteLockedByCurrentThread() || dataLock.holdsAll()
                    || dataLock.shares();
            }

            @Override
            public boolean keepsQueriesWaiting() {
                return engineLock.isWriteLockedByCurrentThread() || dataLock.holdsAll();
            }

            @Override
            public boolean guardsCallers() {
                return guardsCallers;
            }

            @Override
            public void standBehindWaiting() {
                letWaitingIn();
            }
        });
    }

    /**
     * Comes back once every thread that waits for the engine now has been given it: for work that held the engine
     * alone, let it go and will ask for it again, and holds nothing of it meanwhile. Asked at once, the lock could
     * be given to this thread again before a request that waited for the work to end: the readers among them are
     * let in as the work lets go, but among the writers of one phase the order is the JDK lock's, which is not
     * fair (see {@link EnginePhases}). A thread that holds the engine has nobody to stand behind, and one that is
     * interrupted - its scheduler stops - goes on.
     */
    void letWaitingIn() {
        if (heldByCurrentThread()) {
            return;
        }
        for (final Thread waiting : engineLock.waiting()) {
            while (engineLock.waits(waiting)) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                LockSupport.parkNanos(STAND_BEHIND_LOOK_NANOS);
            }
        }
    }

    EngineLock engineLock() {
        return engineLock;
    }

    EngineDataLock dataLock() {
        return dataLock;
    }

    CatalogReadings readings() {
        return readings;
    }

    boolean parallelWrites() {
        return parallelWrites;
    }

    /** Takes the engine alone for a request that may change anything, the catalog included. */
    public void lockAlone() {
        // It waits for the engine sharing no database: a statement that waits for one of them shares the engine,
        // and would keep it from this request for good. Once it holds the engine it needs none.
        final EngineDatabaseHolds databases = databaseHolds.get();
        if (databases != null) {
            databases.releaseAll();
        }
        engineLock.writeLock().lock();
        readings.dropped();
    }

    /**
     * Takes one database and the data alone, sharing the engine, as a statement that changes that database alone
     * does (see {@link EngineScriptedLocks#aloneInDatabase}): for what the engine does to one database outside a
     * request, on a thread that holds nothing of the engine. The two are waited for in turn, neither held while
     * the other is waited for.
     *
     * @param database the database's name
     * @return what to hand to {@link #unlockLocal}
     */
    EngineDatabaseHolds lockLocal(final String database) {
        final EngineDatabaseHolds holds = new EngineDatabaseHolds(engineLock, dataLock, databaseLocks);
        arrive();
        engineLock.readLock().lock();
        holds.takeWithAllData(database);
        // The database's part of the catalog changes from here: what was read of the catalog is dropped.
        readings.dropped();
        return holds;
    }

    /**
     * Lets go of what {@link #lockLocal} took.
     *
     * @param holds what it answered
     */
    void unlockLocal(final EngineDatabaseHolds holds) {
        readings.dropped();
        dataLock.releaseAll();
        holds.releaseAll();
        engineLock.readLock().unlock();
    }

    /**
     * Whether a refresh of a dynamic table sent for itself shares the engine on this engine (see
     * {@link SharedRefreshHolds}): where sessions compute beside each other and statements hold the rows of single
     * tables, and a refresh may let the engine go while it computes.
     *
     * @return false where such a refresh holds the engine alone
     */
    boolean refreshesSharing() {
        return parallelWrites && dataLock.byDatabase() && engine.getConfig().isDynamicTableRefreshBesideRequests();
    }

    /**
     * Runs the scheduler's refreshes of one turn of its sweep sharing the engine, each taking of the data what its
     * steps need, as a session's ALTER DYNAMIC TABLE … REFRESH does where {@link #refreshesSharing}. The calling
     * thread holds nothing of the engine.
     *
     * @param work the refreshes
     */
    void runRefreshingSharing(final Runnable work) {
        final EngineDatabaseHolds databases = new EngineDatabaseHolds(engineLock, dataLock, databaseLocks);
        final EngineRefreshHolds refreshing = new EngineRefreshHolds(engineLock, dataLock, databases);
        arrive();
        engineLock.readLock().lock();
        final DatabaseReader displaced = DatabaseReads.bind(databases);
        databaseHolds.set(databases);
        final SharedRefreshHolds enclosing = SharedRefresh.begin(refreshing);
        try {
            work.run();
        } finally {
            SharedRefresh.end(enclosing);
            refreshing.releaseHeld();
            databaseHolds.remove();
            DatabaseReads.restore(displaced);
            databases.releaseAll();
            engineLock.readLock().unlock();
        }
    }

    /** Takes the data alone, sharing the engine: for what changes rows and no object of the catalog. */
    void lockData() {
        arrive();
        engineLock.readLock().lock();
        dataLock.takeAll();
    }

    /** Lets go of what {@link #lockData} took. */
    void unlockData() {
        dataLock.releaseAll();
        engineLock.readLock().unlock();
    }

    /** Lets go of what {@link #lockAlone} took. */
    public void unlockAlone() {
        engineLock.writeLock().unlock();
    }

    /**
     * Does work alone on the engine: what ends a session, or drops what it left. A thread that shares the engine
     * already cannot take it alone, and does the work under what it holds.
     *
     * @param work the work
     */
    public void runAlone(final Runnable work) {
        if (engineLock.getReadHoldCount() > 0 && !engineLock.isWriteLockedByCurrentThread()) {
            work.run();
            return;
        }
        lockAlone();
        try {
            work.run();
        } finally {
            unlockAlone();
        }
    }

    /** The requests the calling thread runs from here on keep what they read of the catalog between them. */
    public void bindReadings() {
        CatalogReadings.bind(readings);
    }

    /** Ends what {@link #bindReadings} began. */
    public void unbindReadings() {
        CatalogReadings.unbind();
    }

    /**
     * A request that holds nothing of the engine is about to share it: it stands behind a statement that was passed
     * over for a database and the data by the requests that arrived before this one (see {@link EngineWaitingTurn}).
     * A thread that holds the engine already goes on.
     */
    private void arrive() {
        dataLock.turn().standBehind(engineLock);
    }

    /** Shares the engine and its data with the other requests that only read. */
    void lockShared() {
        arrive();
        engineLock.readLock().lock();
        dataLock.share();
    }

    /** Lets go of what {@link #lockShared} took. */
    void unlockShared() {
        dataLock.unshare();
        engineLock.readLock().unlock();
    }

    /**
     * Whether the calling thread holds the engine already, alone or shared: a statement it sends from inside the
     * request that holds it runs under that hold.
     *
     * @return true inside a request
     */
    public boolean heldByCurrentThread() {
        return engineLock.isWriteLockedByCurrentThread() || engineLock.getReadHoldCount() > 0;
    }

    /**
     * Runs a request holding what it needs of the engine: shared and reading for a script that only reads, alone
     * for anything that may change more than rows - decided from the parse tree, and from the bodies the request's
     * names reach - and, where sessions compute beside each other, shared with the data taken only to apply what
     * a statement computed (see {@code OptimisticWrite}, {@code OptimisticRead}, {@code ScriptedRequest}).
     *
     * @param sql     the request's text
     * @param session the session it runs in
     * @param request its work
     * @return the request's result
     */
    public ExecutionResult run(final String sql, final RequestSession session, final HeldRequest request) {
        if (heldByCurrentThread()) {
            // Sent from inside a request of this thread: it runs under what that request holds.
            return request.run(!engineLock.isWriteLockedByCurrentThread(), null, null, null);
        }
        // Where sessions run beside each other the request shares each database it reads, from here to its end.
        final EngineDatabaseHolds databases = parallelWrites
            ? new EngineDatabaseHolds(engineLock, dataLock, databaseLocks) : null;
        if (databases == null) {
            return runHolding(sql, session, request, null);
        }
        final DatabaseReader displaced = DatabaseReads.bind(databases);
        databaseHolds.set(databases);
        try {
            return runHolding(sql, session, request, databases);
        } finally {
            databaseHolds.remove();
            DatabaseReads.restore(displaced);
            databases.releaseAll();
        }
    }

    private ExecutionResult runHolding(final String sql, final RequestSession session, final HeldRequest request,
                                       final EngineDatabaseHolds databases) {
        // A query that waits with the engine given up takes it alone first: sharing it, it would keep it for the wait.
        final boolean reads = ReadOnlyRequest.reads(sql) && !StatementsHoldingRows.waitsReleased(sql);
        // A statement that changes its own session alone shares the engine as a request that only reads does:
        // what it writes is bound to the thread that serves the session. An engine that keeps a write-ahead log
        // logs it, and a log that owes a checkpoint takes it as the statement ends, so there it runs alone.
        boolean readOnly = reads || !engine.getConfig().isWalEnabled() && SessionOnlyRequest.candidate(sql);
        final boolean carriesOut = !reads;
        // One that changes its session alone and reads no row holds none of the data.
        final boolean rowless = !reads && readOnly && parallelWrites && SessionOnlyRequest.readsNoRows(sql);
        // A DML statement of an autocommit session may compute its changes under the shared lock and take
        // the engine alone only to apply them (see OptimisticWrite).
        final boolean beside = !readOnly && parallelWrites && session.isAutoCommit() && !session.isInTransaction();
        // A query may read without holding the data, so that no other session's statement waits for it to
        // apply its changes (see OptimisticRead). One of an open transaction reads its transaction's changes over
        // the rows the same way, as a DML statement of the transaction does while it computes.
        OptimisticReadGate reading = reads && parallelWrites && ParallelReadRequest.candidate(sql)
            ? readingGate() : null;
        // So may a DML statement of an open transaction: its changes stay in the transaction's write set, and
        // it holds the data alone only to settle which tables the transaction holds from then on.
        EngineComputingGate computing = !readOnly && parallelWrites && ParallelDmlRequest.candidate(sql)
            ? new EngineComputingGate(dataLock) : null;
        // A COMMIT or a ROLLBACK of a transaction that holds nothing but rows applies or drops them holding
        // alone what the transaction's end writes, as a block's COMMIT does: the rows of the tables it changed
        // and the streams that record them, or all of the data where its end reaches more.
        final boolean endsRows = !readOnly && parallelWrites && computing == null
            && session.isInTransaction() && ParallelDmlRequest.endsTransaction(sql);
        if (endsRows) {
            computing = new EngineComputingGate(dataLock);
        }
        // A block or a procedure may run its statements beside other sessions' requests, each taking what
        // it needs as it begins (see ScriptedRequest). On an engine that logs, each of its statements goes to
        // the write-ahead log where it ran, rather than the CALL, which a replay could not run between the
        // statements other sessions committed meanwhile.
        final ScriptedLocks scripted = beside && computing == null
            && ScriptedStatements.request(sql)
            ? new EngineScriptedLocks(engineLock, dataLock, readings, databases) : null;
        // A refresh of a dynamic table sent for itself shares the engine, and takes of the data what each of its
        // steps needs: it changes the table's own rows and no object another statement reads without holding
        // them (see SharedRefreshHolds).
        final EngineRefreshHolds refreshing = beside && computing == null && scripted == null && refreshesSharing()
            && LoneRefreshRequest.candidate(sql) ? new EngineRefreshHolds(engineLock, dataLock, databases) : null;
        Set<String> canceledBefore = null;
        if (carriesOut) {
            // An abort of another session is carried out as the request is read, before it waits for the
            // engine: that session ends what it runs now rather than running on to its end and committing.
            // Whether the session may is judged as the session: with its user and its roles.
            final SecurityManager security = engine.getSecurityManager();
            final SessionContext context = security.getSessionContext();
            final SessionSettings bound = context.getBoundSettings();
            context.bindSettings(session.getSettings());
            try {
                RequestSessionAborts.carryOut(sql, session.getSettings().getSessionNumber(),
                    engine.getSessionDirectory(), security);
                // So is a cancel of a running statement, which holds the engine until it ends.
                canceledBefore = RequestQueryCancels.carryOut(sql, security);
            } finally {
                if (bound == null) {
                    context.unbindSettings();
                } else {
                    context.bindSettings(bound);
                }
            }
        }
        final int aloneBefore = engineLock.getWriteHoldCount();
        final int sharedBefore = engineLock.getReadHoldCount();
        try {
            arrive();
            try {
                if (reading != null) {
                    engineLock.readLock().lock();
                    // Judged under the shared lock, which holds the catalog still - and sharing the databases the
                    // request names, which a statement of another session may be changing one at a time.
                    DatabaseLocalStatements.readNamed(sql, session.getCurrentDatabase());
                    if (!ParallelReadRequest.reachesRowsOnly(engine.getCatalog(), sql, session.getSettings(),
                            session.getCurrentDatabase(), session.getCurrentSchema())) {
                        dataLock.share();
                        reading = null;
                    }
                } else if (rowless) {
                    engineLock.readLock().lock();
                } else if (readOnly) {
                    lockShared();
                }
                if (readOnly) {
                    // Judged under the shared lock, which holds the catalog still: a body one of the request's
                    // names stands for may write, and then the request runs alone, before anything of it has
                    // run. So does a read of a stream inside an open transaction, which may wait for another
                    // session's transaction that holds the stream (see TableLockGate#requireStreamFree).
                    // So does a request of several statements one of which reaches a wait its own text does not
                    // show - a view's: the wait gives the engine up between two statements (see DeferredWaits).
                    if (ReadOnlyBodies.reachWrite(engine.getCatalog(), sql, session.getSettings())
                            || session.isInTransaction()
                                && ReadOnlyBodies.reachesStream(engine.getCatalog(), sql, session.getSettings())
                            || reads && StatementsHoldingRows.several(sql)
                                && ReadOnlyBodies.reachWait(engine.getCatalog(), sql, session.getSettings())) {
                        if (reading != null || rowless) {
                            engineLock.readLock().unlock();
                            reading = null;
                        } else {
                            unlockShared();
                        }
                        lockAlone();
                        readOnly = false;
                    }
                } else if (computing != null) {
                    engineLock.readLock().lock();
                    DatabaseLocalStatements.readNamed(sql, session.getCurrentDatabase());
                    // Judged under the shared lock, which holds the catalog still: a statement that reaches more
                    // than tables' rows runs alone, before anything of it has run.
                    if (endsRows) {
                        if (engine.getTransactionManager().endsOverRowsOnly(session.getTransactionId())) {
                            computing.takeExclusiveOver(engine.getTransactionManager().rowsToHold(
                                session.getTransactionId()), Collections.<RowsLocked>emptySet());
                        } else {
                            engineLock.readLock().unlock();
                            lockAlone();
                            computing = null;
                        }
                    } else if (!ParallelDmlRequest.reachesRowsOnly(engine.getCatalog(), sql, session.getSettings())) {
                        engineLock.readLock().unlock();
                        lockAlone();
                        computing = null;
                    }
                } else if (scripted != null) {
                    lockShared();
                } else if (refreshing != null) {
                    engineLock.readLock().lock();
                } else {
                    lockAlone();
                }
            } catch (final RuntimeException | Error unjudged) {
                // Judging the request failed holding what it was judged under, which no one else would let go.
                if (engineLock.getWriteHoldCount() > aloneBefore) {
                    engineLock.writeLock().unlock();
                } else if (engineLock.getReadHoldCount() > sharedBefore) {
                    if (computing != null) {
                        computing.release();
                    }
                    if (computing != null || reading != null || rowless || refreshing != null) {
                        engineLock.readLock().unlock();
                    } else {
                        unlockShared();
                    }
                }
                throw unjudged;
            }
            // A query that only shares the engine sleeps its waits at its end with what it shares given up.
            final boolean shares = readOnly;
            final EngineLockRelease enclosingWaits = shares ? DeferredWaits.offer(sharedRelease(databases)) : null;
            final SharedRefreshHolds enclosingRefresh = refreshing == null ? null : SharedRefresh.begin(refreshing);
            try {
                return request.run(readOnly, computing, scripted, reading);
            } finally {
                if (refreshing != null) {
                    SharedRefresh.end(enclosingRefresh);
                }
                if (shares) {
                    DeferredWaits.restore(enclosingWaits);
                }
                if (reading != null) {
                    if (reading.holdsData()) {
                        dataLock.unshare();
                    }
                    engineLock.readLock().unlock();
                } else if (readOnly && rowless) {
                    engineLock.readLock().unlock();
                } else if (readOnly) {
                    unlockShared();
                } else if (scripted != null) {
                    scripted.release();
                } else if (computing != null) {
                    computing.release();
                    engineLock.readLock().unlock();
                } else if (refreshing != null) {
                    refreshing.releaseHeld();
                    engineLock.readLock().unlock();
                } else {
                    engineLock.writeLock().unlock();
                }
            }
        } finally {
            if (carriesOut) {
                RequestQueryCancels.end(canceledBefore);
            }
        }
    }

    /** How a query that holds the engine shared and its data not at all comes to share the data. */
    private OptimisticReadGate readingGate() {
        return new OptimisticReadGate() {
            private boolean held;

            @Override
            public void holdData() {
                dataLock.share();
                held = true;
            }

            @Override
            public boolean holdsData() {
                return held;
            }
        };
    }

    /**
     * How a request that waits for another session's table lock gives the engine up meanwhile, so that the holder's
     * own requests can end its transaction (see {@code TableLockGate}): a statement that computed beside others
     * holds the data alone and the engine shared by the time it waits; any other holds the engine alone, or reads
     * and gives nothing up.
     *
     * @return the release, to be registered for the request's thread
     */
    public EngineLockRelease lockRelease() {
        return new EngineLockRelease() {
            private int held;
            private boolean heldData;
            private String heldDatabase;
            private int sharedData;
            private LocalRefusal refusal;

            @Override
            public void release() {
                final EngineDatabaseHolds holds = databaseHolds.get();
                if (holds != null && holds.refusal() != null && holds.alone() != null) {
                    // It holds one database alone sharing the data: it lets both go while it waits, and takes
                    // them again as it took them (see EngineScriptedLocks#aloneInDatabaseSharingData).
                    refusal = holds.refusal();
                    heldDatabase = holds.alone();
                    sharedData = dataLock.sharesHeld();
                    dataLock.refuseFurther(null);
                    for (int i = 0; i < sharedData; i++) {
                        dataLock.unshare();
                    }
                    holds.releaseAll();
                    engineLock.readLock().unlock();
                    return;
                }
                heldData = dataLock.holdsAll();
                if (heldData) {
                    dataLock.releaseAll();
                    // A database held alone is let go too: the holder of the lock waited for may read it.
                    final EngineDatabaseHolds databases = databaseHolds.get();
                    heldDatabase = databases == null ? null : databases.alone();
                    if (databases != null) {
                        databases.releaseAll();
                    }
                    engineLock.readLock().unlock();
                    return;
                }
                held = engineLock.getWriteHoldCount();
                for (int i = 0; i < held; i++) {
                    engineLock.writeLock().unlock();
                }
            }

            @Override
            public void pause(final long millis) throws InterruptedException {
                Thread.sleep(millis);
            }

            @Override
            public boolean sharesOnly() {
                final EngineDatabaseHolds holds = databaseHolds.get();
                // As release() goes: neither a database held alone sharing the data, nor the data, nor the engine.
                return !(holds != null && holds.refusal() != null && holds.alone() != null) && !dataLock.holdsAll()
                    && engineLock.getWriteHoldCount() == 0 && engineLock.getReadHoldCount() > 0;
            }

            @Override
            public boolean givesAllUp() {
                // As release() goes: the engine alone, with neither the data nor a database held beside it.
                final EngineDatabaseHolds holds = databaseHolds.get();
                return !(holds != null && holds.refusal() != null && holds.alone() != null) && !dataLock.holdsAll()
                    && engineLock.isWriteLockedByCurrentThread() && engineLock.getReadHoldCount() == 0;
            }

            @Override
            public void reacquire() {
                arrive();
                if (refusal != null) {
                    engineLock.readLock().lock();
                    databaseHolds.get().takeSharingData(heldDatabase);
                    for (int i = 1; i < sharedData; i++) {
                        dataLock.share();
                    }
                    dataLock.refuseFurther(refusal);
                    return;
                }
                if (heldData) {
                    engineLock.readLock().lock();
                    if (heldDatabase == null) {
                        dataLock.takeAll();
                        return;
                    }
                    // Neither held while the other is waited for (see EngineDatabaseHolds#takeWithAllData).
                    databaseHolds.get().takeWithAllData(heldDatabase);
                    return;
                }
                for (int i = 0; i < held; i++) {
                    lockAlone();
                }
            }
        };
    }

    /**
     * How a request that only shares the engine gives up everything it shares - the data, each database it read,
     * the engine - and shares the engine and the data again: for a query that has its rows and sleeps before it
     * answers (see {@code DeferredWaits}). Nothing it read before is read again after.
     *
     * @param databases what the request shares of the databases, or null where requests share none
     * @return the release
     */
    private EngineLockRelease sharedRelease(final EngineDatabaseHolds databases) {
        return new EngineLockRelease() {
            private int shared;
            private int sharedData;

            @Override
            public void release() {
                sharedData = dataLock.sharesHeld();
                for (int i = 0; i < sharedData; i++) {
                    dataLock.unshare();
                }
                if (databases != null) {
                    databases.releaseAll();
                }
                shared = engineLock.getReadHoldCount();
                for (int i = 0; i < shared; i++) {
                    engineLock.readLock().unlock();
                }
            }

            @Override
            public void pause(final long millis) throws InterruptedException {
                Thread.sleep(millis);
            }

            @Override
            public void reacquire() {
                // In the order a request that reads takes them.
                arrive();
                for (int i = 0; i < shared; i++) {
                    engineLock.readLock().lock();
                }
                for (int i = 0; i < sharedData; i++) {
                    dataLock.share();
                }
            }
        };
    }

    /**
     * {@link #lockRelease} for a run the engine starts on a thread of its own, which holds the engine alone and,
     * taken after it, the engine's monitor: a wait gives both up. The engine is taken back never waiting for it
     * longer than a moment under the monitor, which a request that holds the engine may itself wait for.
     *
     * @return the release, to be registered for the run's thread while it holds the monitor
     */
    EngineLockRelease scheduledRunRelease() {
        return new EngineLockRelease() {
            private int held;

            @Override
            public void release() {
                held = engineLock.getWriteHoldCount();
                for (int i = 0; i < held; i++) {
                    engineLock.writeLock().unlock();
                }
            }

            @Override
            public void pause(final long millis) throws InterruptedException {
                // The monitor is let go for as long as this waits.
                engine.wait(millis);
            }

            @Override
            public void reacquire() {
                // The engine is asked for a moment at a time, in its queue so that the requests sharing it do not
                // keep it for good, and the monitor let go between two asks for the request that needs it to end.
                boolean interrupted = false;
                boolean taken = held == 0;
                while (!taken) {
                    try {
                        taken = engineLock.writeLock().tryLock(SCHEDULED_RUN_ASK_MILLIS, TimeUnit.MILLISECONDS);
                        if (!taken) {
                            engine.wait(1L);
                        }
                    } catch (final InterruptedException interruption) {
                        interrupted = true;
                    }
                }
                for (int i = 1; i < held; i++) {
                    engineLock.writeLock().lock();
                }
                readings.dropped();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }
}
