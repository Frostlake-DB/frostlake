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

import dev.frostlake.config.EngineConfig;
import dev.frostlake.config.S3PathResolver;
import dev.frostlake.executor.ApartRecording;
import dev.frostlake.executor.CallDepth;
import dev.frostlake.executor.DynamicTableLogSink;
import dev.frostlake.executor.DynamicTableRefreshReplay;
import dev.frostlake.executor.HeapGuard;
import dev.frostlake.executor.InheritedSessionParameters;
import dev.frostlake.executor.LoneRefreshRequest;
import dev.frostlake.executor.OwnSessionStatementSink;
import dev.frostlake.executor.ParallelDmlRequest;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.QueryResultCache;
import dev.frostlake.executor.ReadsLog;
import dev.frostlake.executor.RecordedReads;
import dev.frostlake.executor.ReplayedRefresh;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.executor.StatementBoundaries;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.executor.StatementNesting;
import dev.frostlake.executor.commands.NewDataReads;
import dev.frostlake.executor.udf.HandlerCall;
import dev.frostlake.executor.udf.RunningEngine;
import dev.frostlake.executor.udf.UdfLanguageRuntime;
import dev.frostlake.executor.udf.UdfRuntimes;
import dev.frostlake.executor.udf.UserAggregates;
import dev.frostlake.functions.FunctionRegistry;
import dev.frostlake.metastore.BuiltInObjects;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.CounterDraw;
import dev.frostlake.metastore.LoggedStatementText;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.metastore.SecretLiteralMask;
import dev.frostlake.metastore.StatementAnswers;
import dev.frostlake.metastore.StatementDraws;
import dev.frostlake.metastore.TemporaryObjects;
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.AlertExecution;
import dev.frostlake.metastore.model.AlertState;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.NewDataWatch;
import dev.frostlake.metastore.model.RefreshTrigger;
import dev.frostlake.metastore.model.RefreshTriggers;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Sequence;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.TaskExecution;
import dev.frostlake.metastore.model.TaskState;
import dev.frostlake.metastore.model.User;
import dev.frostlake.parser.SqlSyntaxException;
import dev.frostlake.persistence.AppliedRefresh;
import dev.frostlake.persistence.AutoSaveGuard;
import dev.frostlake.persistence.CatalogSnapshot;
import dev.frostlake.persistence.CheckpointDebt;
import dev.frostlake.persistence.CheckpointFiles;
import dev.frostlake.persistence.CheckpointRule;
import dev.frostlake.persistence.CheckpointStore;
import dev.frostlake.persistence.CounterMark;
import dev.frostlake.persistence.DataDirectory;
import dev.frostlake.persistence.DataDirectoryException;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.HeldReplica;
import dev.frostlake.persistence.InterruptHold;
import dev.frostlake.persistence.LaterLogException;
import dev.frostlake.persistence.LoggedRefreshRecord;
import dev.frostlake.persistence.LoggedRun;
import dev.frostlake.persistence.MemoryTableDataStore;
import dev.frostlake.persistence.PersistenceManager;
import dev.frostlake.persistence.PurgedFileHold;
import dev.frostlake.persistence.QueryPointLog;
import dev.frostlake.persistence.QueryPointSnapshot;
import dev.frostlake.persistence.RefreshRowsFiles;
import dev.frostlake.persistence.ReplicaRefreshFiles;
import dev.frostlake.persistence.ReplicaRefreshListener;
import dev.frostlake.persistence.ReplicaRefreshOutcome;
import dev.frostlake.persistence.RestoredData;
import dev.frostlake.persistence.RunSnapshots;
import dev.frostlake.persistence.WalRecord;
import dev.frostlake.persistence.WalRecordType;
import dev.frostlake.persistence.WalReplayFailure;
import dev.frostlake.persistence.WalReplaySchedule;
import dev.frostlake.persistence.WalStatementKinds;
import dev.frostlake.persistence.WriteAheadLog;
import dev.frostlake.replication.ReplicationPeers;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.security.SessionContext;
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.security.SessionSettings;
import dev.frostlake.security.StoredSecretCipher;
import dev.frostlake.security.StoredSecretKeyException;
import dev.frostlake.storage.RecordedResult;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.StatementResults;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.stream.StreamManager;
import dev.frostlake.system.SystemViews;
import dev.frostlake.task.TaskExecutor;
import dev.frostlake.task.TaskScheduler;
import dev.frostlake.transaction.AppendedRecord;
import dev.frostlake.transaction.DataHeldOutcome;
import dev.frostlake.transaction.EngineLockRelease;
import dev.frostlake.transaction.OptimisticWrite;
import dev.frostlake.transaction.ScriptedRequest;
import dev.frostlake.transaction.TableLockGate;
import dev.frostlake.transaction.Transaction;
import dev.frostlake.transaction.TransactionManager;
import dev.frostlake.transaction.TransactionState;
import dev.frostlake.transaction.WalSink;
import dev.frostlake.transaction.WalStatementContext;
import dev.frostlake.transaction.WriteSetSavepoint;
import dev.frostlake.values.VariantJsonFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Main Database SQL Engine
 * Provides a complete SQL engine implementing Snowflake DB features
 */
public class DatabaseEngine {

    /** What a logged statement's context names the task it ran in the body of, and its graph run's configuration, by. */
    private static final String IN_TASK = "#task";
    private static final String IN_TASK_CONFIG = "#task-config";
    /** How long a shutdown lets the statements still running go on before it cancels them. */
    private static final long SHUTDOWN_GRACE_MILLIS = 3_000L;
    /** How long it waits for the canceled ones. */
    private static final long SHUTDOWN_LIMIT_MILLIS = 3_000L;

    private static final Logger logger = LoggerFactory.getLogger(DatabaseEngine.class);

    /** The refusal of a statement while applied work is missing from the write-ahead log. */
    private static final String LOG_BEHIND_REFUSAL = "The write-ahead log could not record work already applied, and"
        + " no checkpoint could be written since; no statement runs until one is, but for a COMMIT or a ROLLBACK";
    /** The refusal of a COMMIT then. */
    private static final String COMMIT_BEHIND_REFUSAL = "Failed to commit transaction: the write-ahead log does not hold"
        + " work applied before it, which a restart would lose from under it; the transaction was rolled back";
    /** What the failure of work that is applied and not logged ends with. */
    private static final String STANDS_UNLOGGED = "; its work is applied and not on the disk: a restart loses it unless a"
        + " checkpoint is written before";
    /** How many times as long as a checkpoint that failed took no read tries the next. */
    private static final long BEHIND_READS_WAIT = 10L;

    /** The refusal of a statement that reaches the engine once it has shut down. */
    public static final String SHUT_DOWN_REFUSAL = "The engine has shut down: the statement was not run";

    private final EngineConfig config;
    private final Catalog catalog;
    private final StorageEngine storageEngine;
    private final FunctionRegistry functionRegistry;
    private final TransactionManager transactionManager;
    private final SystemViews systemViews;
    private final QueryExecutor queryExecutor;
    private final StreamManager streamManager;
    private final TaskScheduler taskScheduler;
    /** The lock a wrapper serves this engine's requests under, or null (see {@link #setExclusiveLock}). */
    private volatile ExclusiveEngineLock exclusiveLock;
    /** The locks its clients serve their requests under, once one asked (see {@link #access}). */
    private volatile EngineAccess access;
    private final Object accessMaking = new Object();
    /** How it gives copies of its databases and refreshes its secondary ones. */
    private final DatabaseReplication replication = new DatabaseReplication(this);
    /**
     * What work the engine does on a thread of its own holds from before it asks for the monitor until it is done,
     * while the engine has no lock, and what the locks are made holding: such work has ended, or has not read
     * whether there is a lock, by the time there is one (see {@link #enterExclusive}). Taken before the monitor, and
     * by no thread that holds the monitor.
     */
    private final ReentrantLock monitorWork = new ReentrantLock();
    /** What {@link #enterExclusive} answers for work that runs on the monitor: giving it back ends the work. */
    private final ExclusiveEngineLock onMonitor = new ExclusiveEngineLock() {
        @Override
        public boolean acquire() {
            monitorWork.lock();
            return true;
        }

        @Override
        public void release() {
            monitorWork.unlock();
        }

        @Override
        public boolean acquireShared() {
            return false;
        }

        @Override
        public void releaseShared() {
            // Never shared: the work holds the monitor.
        }

        @Override
        public boolean keepsStill() {
            return Thread.holdsLock(DatabaseEngine.this);
        }

        @Override
        public boolean guardsCallers() {
            return false;
        }
    };
    private final SessionContext sessionContext;
    private final SecurityManager securityManager;
    private final PersistenceManager persistenceManager;
    private WriteAheadLog wal;            // durability.walEnabled: append committed transactions, replay on startup
    /** Beside the log: the time-travel points of the statements it holds no record of (see QueryPointLog). */
    private QueryPointLog pointLog;
    private boolean replaying = false;    // true while replaying the WAL on startup (suppresses re-logging)
    /** The logged transactions recovery could not re-apply at startup; see {@link #getWalReplayFailures()}. */
    private final List<WalReplayFailure> walReplayFailures = new ArrayList<>();
    /** Committed transactions appended since the last WAL checkpoint, by whichever threads commit. */
    private final AtomicInteger txnsSinceCheckpoint = new AtomicInteger();
    /** How many transaction records this engine appended to the WAL: what places a logged statement on replay. */
    private final AtomicLong walAppends = new AtomicLong();
    private long checkpointSeq = 0;       // monotonic sequence for naming checkpoint snapshot directories

    /** When a checkpoint pays, where durability.checkpointInterval leaves it to the engine. */
    private final CheckpointRule checkpointRule = new CheckpointRule();
    /** See {@link #checkpoints()}. */
    private CheckpointStore checkpointStore;
    /** The directory the engine keeps its data in, held until it shuts down; null where none is named. */
    private DataDirectory dataDirectory;
    /** The write-ahead log's directory, locked against a second process, where no data directory is named; or null. */
    private DataDirectory logDirectory;
    /** What the engine found there as it started; null without a data directory. */
    private RestoredData restoredData;
    /** The checkpoint the recovery restored, or null; and how many records the log held after it. */
    private String recoveredCheckpoint;
    private int recoveredRecords;
    /** Whether the log is still to be copied aside before a checkpoint cuts what recovery could not re-apply. */
    private boolean failedLogUnkept;

    /** Where a load's purge keeps its files until a checkpoint holds the load; null without a write-ahead log. */
    private PurgedFileHold purgedFileHold;

    /** How many purged files the recovery put back for the replayed loads to read. */
    private int restoredPurgedFiles;
    /** When this engine started: the instant its built-in objects are created at (see BuiltInObjects). */
    private final Instant started;

    public DatabaseEngine() {
        this(new EngineConfig());
    }

    public DatabaseEngine(final EngineConfig config) {
        logger.info("Initializing Frostlake SQL Engine");

        this.started = StatementClock.instant();
        DataDirectory.configure(config);
        this.config = config;
        // Hand every discovered language runtime this engine's configuration (e.g. python.runtime, python.venv). A
        // runtime keeps what the configuration chooses for this engine, found by the engine each statement runs for
        // (see RunningEngine), and engines configured alike share it; without the optional udf modules the loop is
        // empty.
        for (final UdfLanguageRuntime udfRuntime : UdfRuntimes.all()) {
            udfRuntime.configure(config);
        }
        this.catalog = new Catalog();
        this.catalog.setAccountLocator(config.getAccountId());
        this.storageEngine = new StorageEngine();
        this.storageEngine.setEnforcePrimaryKey(config.isEnforcePrimaryKey());
        this.storageEngine.setEnforceUniqueKey(config.isEnforceUniqueKey());
        this.storageEngine.setTimeTravelEnabled(config.isTimeTravelEnabled());
        this.storageEngine.setChunkStatistics(config.isStorageClustering());
        this.storageEngine.setSharedCells(config.isStorageSharedCells());
        this.storageEngine.setMaxRetainedRows(config.getTimeTravelMaxRetainedRows());
        this.sessionContext = new SessionContext();
        this.functionRegistry = new FunctionRegistry(catalog, sessionContext, config);
        this.transactionManager = new TransactionManager(catalog, storageEngine);
        this.systemViews = new SystemViews(catalog, storageEngine);
        this.streamManager = new StreamManager(catalog);
        this.securityManager = new SecurityManager(catalog, sessionContext);
        this.persistenceManager = new PersistenceManager(config);
        this.queryExecutor = new QueryExecutor(catalog, storageEngine, functionRegistry, transactionManager, config);
        this.queryExecutor.setDatabaseEngine(this);
        this.queryExecutor.setSecurityManager(securityManager);
        // Share the S3 -> local resolver with the catalog so stage ops (LIST/GET/PUT/REMOVE) honor the same
        // mapping as IMPORTS JAR loading. Set before any persistence restore (loadCatalog) below.
        this.catalog.setS3PathResolver(queryExecutor.getS3PathResolver());
        // Let the catalog stamp the session's current role as owner on newly-created objects.
        this.catalog.setSessionContext(sessionContext);
        // A session runs with what its user and the account set for the parameters it does not set itself.
        sessionContext.setInheritedParameters(new InheritedSessionParameters(catalog));
        this.transactionManager.setSessionContext(sessionContext);

        // Create TaskExecutor that delegates to QueryExecutor. Each task statement passes through the
        // same statement-end autocommit chokepoint as top-level execute(): the scheduler thread has
        // its own thread-local implicit transaction, and without the commit here a task's DML stayed
        // uncommitted forever — invisible to every other thread.
        final TaskExecutor taskExecutor = new TaskExecutor() {
            @Override
            public int execute(final String sql) {
                // DML statements report their affected-row count as a Snowflake-style result set.
                return (int) new ExecutionResult(true, executeQuery(sql), null).getRowsAffected();
            }

            @Override
            public List<ResultSet> executeQuery(final String sql) {
                // Serialize with direct-connection statements (same monitor): the scheduler thread
                // must not interleave with an interactive statement inside the engine's procedural
                // state. A request that may wait for a table lock runs alone under its own engine's lock
                // already, and gives that lock up while it waits: holding the monitor too, it would keep
                // every request that takes the engine's lock meanwhile waiting for the monitor, the
                // holder's COMMIT among them (see TableLockGate). One sent for a statement another thread runs is
                // held for by that thread, which waits for it: it would wait for that thread for good.
                if (TableLockGate.mayWait() || runsLent()) {
                    return runTaskStatement(sql);
                }
                // The wrapper's lock before the monitor, as every thread of the engine takes the two.
                final ExclusiveEngineLock held = enterExclusive();
                try {
                    synchronized (DatabaseEngine.this) {
                        return runTaskStatement(sql);
                    }
                } finally {
                    leaveExclusive(held);
                }
            }

            /** One statement of a task's run, ended as a top-level statement ends. */
            private List<ResultSet> runTaskStatement(final String sql) {
                persistenceManager.noteStatementExecuted();
                final EngineConfig displaced = RunningEngine.enter(config);
                try {
                    final List<ResultSet> results = queryExecutor.execute(sql);
                    transactionManager.autocommitStatementEnd();
                    if (Boolean.TRUE.equals(refreshesAsPublished.get())) {
                        // The log holds what the schedule's refresh published and not its statement, whose query ID
                        // is a point a time-travel read may name.
                        keepUnloggedPoint();
                    }
                    return results;
                } finally {
                    RunningEngine.leave(displaced);
                    scheduledStatementEnded();
                }
            }

            @Override
            public NewDataWatch watchNewData(final String alertName, final String condition, final boolean replaced) {
                return NewDataReads.watch(queryExecutor, alertName, condition, replaced);
            }

            @Override
            public QueryHistory lastRecordedQuery() {
                return queryExecutor.getQueryHistoryTracker().getLastQuery();
            }

            @Override
            public String currentUser() {
                return sessionContext.getDisplayUser();
            }

            @Override
            public List<ResultSet> evaluateCondition(final String sql) {
                if (runsLent()) {
                    return evaluateHeld(sql);
                }
                final ExclusiveEngineLock held = enterExclusive();
                try {
                    synchronized (DatabaseEngine.this) {
                        return evaluateHeld(sql);
                    }
                } finally {
                    leaveExclusive(held);
                }
            }

            /** {@link #evaluateCondition}'s work, under what serializes it. */
            private List<ResultSet> evaluateHeld(final String sql) {
                final EngineConfig displaced = RunningEngine.enter(config);
                try {
                    final List<ResultSet> results = queryExecutor.executeUnrecorded(sql);
                    transactionManager.autocommitStatementEnd();
                    return results;
                } finally {
                    RunningEngine.leave(displaced);
                    scheduledStatementEnded();
                }
            }

            @Override
            public void runScheduled(final Runnable work) {
                // A run inside a request - EXECUTE TASK - runs under what the request holds, and gives that up while
                // it waits for a table lock: the monitor would keep every other request out meanwhile. So does one a
                // handler's worker thread starts, under what the handler's own thread holds while it waits.
                if (TableLockGate.mayWait() || runsLent()) {
                    work.run();
                    return;
                }
                // The whole run alone, as a request that writes runs: its statements, its history rows and the
                // checkpoint after it, none of them beside a session's statement.
                final ExclusiveEngineLock held = enterExclusive();
                // A statement of the run that meets a table or a stream another session's open transaction holds
                // waits for it as a session's statement does, the engine and the monitor given up meanwhile so
                // that the holder's own statements can end its transaction (see TableLockGate).
                final EngineAccess locks = held == null || held == onMonitor ? null : access;
                final EngineLockRelease displaced = locks == null ? null
                    : TableLockGate.register(taskScheduler.sparingTimers(locks.scheduledRunRelease()));
                try {
                    synchronized (DatabaseEngine.this) {
                        // A timer that waited for the engine while it shut down runs nothing.
                        if (!stopped) {
                            work.run();
                        }
                    }
                } finally {
                    if (locks != null) {
                        TableLockGate.restore(displaced);
                    }
                    leaveExclusive(held);
                }
            }

            @Override
            public void runRefreshing(final Runnable work) {
                final EngineAccess locks = access;
                if (TableLockGate.mayWait() || runsLent() || locks == null
                        || !config.isDynamicTableRefreshBesideRequests()) {
                    // Inside a request, on an engine that serves no request beside this thread, or where a refresh
                    // keeps the engine while it computes: as any scheduled run.
                    runScheduled(work);
                    return;
                }
                if (locks.refreshesSharing()) {
                    // Where sessions compute beside each other a refresh shares the engine, and takes of the data
                    // what each of its steps needs (see SharedRefreshHolds): the sweep asks for the engine alone
                    // for none of them.
                    final EngineLockRelease displacedRelease = TableLockGate.register(taskScheduler.sparingTimers(
                        locks.lockRelease()));
                    try {
                        locks.runRefreshingSharing(new Runnable() {
                            @Override
                            public void run() {
                                // A timer that waited for the engine while it shut down runs nothing.
                                if (!stopped) {
                                    work.run();
                                }
                            }
                        });
                    } finally {
                        TableLockGate.restore(displacedRelease);
                    }
                    return;
                }
                // As a session's statement that runs alone: the engine's lock, and not the monitor, which a thread
                // can only let go while it waits on it. A refresh of the work that computes with the engine let go
                // (see QueryExecutor#refreshDynamicTableManually) then holds nothing that another thread of the
                // engine - a scheduled run, a save, a shutdown - would wait for holding the engine alone. Every
                // thread that runs on the monitor takes the engine's lock first, so the lock keeps them apart.
                locks.lockAlone();
                final EngineLockRelease displaced = TableLockGate.register(taskScheduler.sparingTimers(
                    locks.lockRelease()));
                try {
                    // A timer that waited for the engine while it shut down runs nothing.
                    if (!stopped) {
                        work.run();
                    }
                } finally {
                    TableLockGate.restore(displaced);
                    locks.unlockAlone();
                }
            }

            @Override
            public void runLooking(final Runnable look) {
                if (runsLent()) {
                    look.run();
                    return;
                }
                final ExclusiveEngineLock lock = exclusiveLock;
                if (lock == null) {
                    // No wrapper serves requests beside this thread: the engine's monitor, as a run takes it, and
                    // with it what keeps the locks from being made before the look has the monitor.
                    final ExclusiveEngineLock alone = enterExclusive();
                    try {
                        synchronized (DatabaseEngine.this) {
                            look.run();
                        }
                    } finally {
                        leaveExclusive(alone);
                    }
                    return;
                }
                final boolean held = lock.acquireShared();
                try {
                    look.run();
                } finally {
                    if (held) {
                        lock.releaseShared();
                    }
                }
            }

            @Override
            public void standBehindWaiting() {
                // Where a run goes on under what its thread holds (see runScheduled) there is nobody to stand behind,
                // and the engine's monitor, which work takes without a wrapper's lock, keeps no order to stand in.
                final ExclusiveEngineLock lock = exclusiveLock;
                if (lock != null && !TableLockGate.mayWait() && !runsLent()) {
                    lock.standBehindWaiting();
                }
            }

            @Override
            public void runInOwnSession(final Runnable run) {
                runInOwnSession(run, null);
            }

            @Override
            public void runInOwnSession(final Runnable run, final Map<String, String> parameters) {
                runAsOwner(run, parameters, null);
            }

            @Override
            public void runAsOwner(final Runnable run, final Map<String, String> parameters, final String owner) {
                // While a run goes on the engine holds work of it that neither the log nor a checkpoint does, but for
                // the schedule's refresh of a dynamic table, which logs what it publishes.
                final boolean leavesUnlogged = ownSessionDepth.get().intValue() == 0
                    && RefreshTriggers.current() != RefreshTrigger.SCHEDULED;
                if (leavesUnlogged) {
                    unloggedWork.incrementAndGet();
                }
                final RunLogging logging = leavesUnlogged ? beginRunLogging() : null;
                ownSessionDepth.set(Integer.valueOf(ownSessionDepth.get().intValue() + 1));
                try {
                    queryExecutor.runInOwnSession(run, parameters, owner);
                } finally {
                    ownSessionDepth.set(Integer.valueOf(ownSessionDepth.get().intValue() - 1));
                    try {
                        final boolean keptByLog = logging != null && endRunLogging(logging);
                        if (ownSessionDepth.get().intValue() == 0) {
                            runCompleted(keptByLog);
                        }
                    } finally {
                        if (leavesUnlogged) {
                            unloggedWork.decrementAndGet();
                        }
                    }
                }
            }

            @Override
            public void taskRan(final String key, final Task task, final TaskExecution run, final boolean suspended) {
                if (!logsWhatRunsLeave()) {
                    return;
                }
                final LoggedRun left = new LoggedRun();
                final String[] parts = QualifiedName.parse(key).parts();
                left.database = parts[0];
                left.schema = parts[1];
                left.name = parts[2];
                left.started = task.getState() == TaskState.STARTED;
                left.run = run == null ? null : RunSnapshots.of(run);
                left.returnValue = task.getLastReturnValue();
                left.failedGraphRuns = task.getFailureCount();
                left.lastRunSuspended = suspended;
                logRun(left);
            }

            @Override
            public void alertEvaluated(final String database, final String schema, final Alert alert,
                                       final AlertExecution execution) {
                if (!logsWhatRunsLeave()) {
                    return;
                }
                final LoggedRun left = new LoggedRun();
                left.ofAlert = true;
                left.database = database;
                left.schema = schema;
                left.name = alert.getName();
                left.started = alert.getState() == AlertState.STARTED;
                left.evaluation = RunSnapshots.of(execution);
                left.wasAutoSuspended = alert.getWasAutoSuspended();
                logRun(left);
            }

            @Override
            public boolean ranAlready() {
                return queryExecutor.replaysRunsLoggedApart();
            }
        };

        this.taskScheduler = new TaskScheduler(catalog, taskExecutor);
        this.taskScheduler.boundTimerThreads(config.getTaskSchedulerMaxThreads());

        // Wire up dependencies
        queryExecutor.setStreamManager(streamManager);
        queryExecutor.setOwnSessionStatementSink(new OwnSessionStatementSink() {
            @Override
            public boolean logApart(final String statementText, final ApartRecording recorded) {
                return logRunApart(statementText, recorded);
            }

            @Override
            public boolean logWhereItRan(final String statementText, final ApartRecording recorded) {
                return logScriptedStatement(statementText, recorded);
            }
        });
        queryExecutor.setDynamicTableLogSink(refreshLogSink());
        queryExecutor.recordedReads().setLog(readsLog());
        transactionManager.setStreamManager(streamManager);
        queryExecutor.setTaskScheduler(taskScheduler);
        functionRegistry.setTaskScheduler(taskScheduler);
        functionRegistry.setTransactionManager(transactionManager);
        functionRegistry.setUserAggregates(new UserAggregates(catalog, queryExecutor));

        initializeSystemObjects();
        // The objects the engine makes for itself are all created at its start.
        BuiltInObjects.stamp(catalog, started);
        this.dataDirectory = DataDirectory.open(config);
        this.logDirectory = DataDirectory.guardLog(config);
        boolean running = false;
        try {
            startOnItsData();
            running = true;
        } finally {
            if (!running) {
                // Refused: the directory and the log are another start's.
                closeLogs();
                letGoOfTheDirectory();
            }
        }
        logger.info("Frostlake SQL Engine initialized successfully");
    }

    /** Lets the data directory go, once nothing of this engine writes into it. */
    private void letGoOfTheDirectory() {
        if (dataDirectory != null) {
            dataDirectory.close();
        }
        if (logDirectory != null) {
            logDirectory.close();
        }
    }

    /** Restores what a former run of the engine kept, and starts what runs by itself. */
    private void startOnItsData() {
        final long start = System.nanoTime();
        queryExecutor.prepareStageRoot();
        initializePersistence();

        // Durability: open the write-ahead log, wire the commit-time sink, and replay any committed work
        // (last checkpoint snapshot + the transactions logged after it) from a prior run.
        this.wal = initWal();
        if (wal != null && config.isImmediateApplyAsked()) {
            logger.warn("{}=false is ignored while {}=true: a replay of the log could not tell what a transaction "
                + "read of another's uncommitted changes", EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY,
                EngineConfig.PROP_DURABILITY_WAL_ENABLED);
        }
        if (wal != null) {
            wireWalSink();
            checkpointSeq = scanMaxCheckpointSeq();
            purgedFileHold = new PurgedFileHold(walDataDir().resolve("wal-purged"));
            purgedFileHold.setGeneration(checkpointSeq);
            queryExecutor.setPurgedFileHold(purgedFileHold);
            replayWal();
            // What a former run wrote of a refresh it never logged names nothing.
            replicaFiles().dropUnfinished();
            if (walReplayFailures.isEmpty()) {
                refreshFiles().keepOnly(namedRefreshFiles);
            }
            namedRefreshFiles.clear();
            if (!unreadableCheckpoints.isEmpty() && dataDirectory != null
                    && !config.isSet(EngineConfig.PROP_DURABILITY_WAL_REPLAY_STRICT)) {
                // Everything before the checkpoint is in its snapshot alone: a server that went on would serve a nearly
                // empty engine under the data's name.
                throw new DataDirectoryException("The data directory " + dataDirectory.path() + " cannot be restored: "
                    + walReplayFailures.get(0).getMessage() + ". Nothing was changed. Bring the directory back from a"
                    + " copy, or start with " + EngineConfig.PROP_DURABILITY_WAL_REPLAY_STRICT
                    + "=false to go on without what the checkpoint held.");
            }
            if (!walReplayFailures.isEmpty() && config.isWalReplayStrict()) {
                // Nothing has started yet but the log, which recovery only read: closing it leaves the log
                // exactly as it was, so a later start (strict or not) finds the same records.
                wal.close();
                throw new IllegalStateException("Write-ahead log recovery could not re-apply "
                    + walReplayFailures.size() + " logged transaction(s) and "
                    + EngineConfig.PROP_DURABILITY_WAL_REPLAY_STRICT + " is true; the first: "
                    + walReplayFailures.get(0));
            }
            convertLog();
            openPointLog();
            wal.noteBeside(besideLogBytes());
            dropUnfinishedCheckpoints();
            for (final WalReplayFailure failure : walReplayFailures) {
                failedLogUnkept |= failure.getRecordIndex() >= 0;
            }
        }
        // A temporary object ends with the session that created it, and none of the sessions whose state a snapshot
        // restored or the log replayed exists any more: whatever they created TEMPORARY is gone.
        TemporaryObjects.drop(catalog, storageEngine, null);
        queryExecutor.discardTemporaryStageFiles(null);
        if (restoredPurgedFiles > 0) {
            // The replay loaded files a purge had taken off their stages, which the hold keeps only until a checkpoint
            // holds those loads.
            checkpoint();
        } else if (checkpointIntervalReached() && config.isWalCheckpointAuto() && walReplayFailures.isEmpty()) {
            // The start just paid for a long log, as one after a crash does: the next need not, and no statement waits.
            checkpoint();
        }

        // After every restore path, so an existing database survives untouched and the
        // exists-check sees the restored world.
        applyConfiguredDefaults();

        taskScheduler.reconcile();
        // Last, so the arming scan sees every task both restore paths brought back.
        if (config.isTaskSchedulerAutoStart()) {
            taskScheduler.start();
            logger.info("Task scheduler auto-started ({}=true)", EngineConfig.PROP_TASKS_AUTOSTART);
        }
        if (config.isReplicationRegistered()) {
            // The other engines of this process find the account for database replication from here on.
            ReplicationPeers.register(this);
        }
        if (dataDirectory != null) {
            dataDirectory.started();
            restoredData = whatWasRestored((System.nanoTime() - start) / 1_000_000L);
            logger.info(restoredData.summary());
            if (restoredData.warning() != null) {
                logger.error(restoredData.warning());
            }
        }
    }

    /**
     * Moves a former version's log into this version's form, now that nothing refuses the start: one that is refused
     * leaves the log to the version that wrote it.
     */
    private void convertLog() {
        try {
            wal.convert();
        } catch (final IOException notWritten) {
            throw new IllegalStateException("Cannot write the write-ahead log at " + config.getWalFile() + ": "
                + notWritten.getMessage(), notWritten);
        }
    }

    /** What the engine holds as it starts on its data directory. */
    private RestoredData whatWasRestored(final long millis) {
        int tables = 0;
        long rows = 0;
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final Table table : schema.getTables()) {
                    tables++;
                    rows += storageEngine.storedRowCount(
                        QualifiedName.key(database.getName(), schema.getName(), table.getName()), false);
                }
            }
        }
        return new RestoredData(dataDirectory.path().toString(), recoveredCheckpoint, recoveredRecords, tables, rows,
            millis, getWalReplayFailures());
    }

    /**
     * What the engine found in its data directory as it started.
     *
     * @return what was restored, or null for an engine without a data directory
     */
    public RestoredData getRestoredData() {
        return restoredData;
    }

    /**
     * The write-ahead log durability asks for: an engine that cannot open it refuses to start, as one whose strict
     * replay fails does, rather than run on without the durability it was configured for.
     */
    private WriteAheadLog initWal() {
        if (!config.isWalEnabled()) {
            return null;
        }
        try {
            return new WriteAheadLog(Path.of(config.getWalFile()), started, StoredSecretCipher.of(config));
        } catch (final Exception e) {
            throw new IllegalStateException("Cannot open the write-ahead log at " + config.getWalFile() + ": "
                + e.getMessage(), e);
        }
    }

    /** Hook the transaction manager so every successful commit appends that transaction's statements to the
     *  WAL and fsyncs (incrementing the since-checkpoint counter for interval-based auto-checkpointing). */
    private void wireWalSink() {
        transactionManager.setWalSink(new WalSink() {
            @Override
            public AppendedRecord appendTransaction(final List<String> statements,
                                                    final List<Instant> instants,
                                                    final List<WalStatementContext> contexts) {
                synchronized (walAppends) {
                    // What the transaction read may be work the log does not hold.
                    if (logBehind.get()) {
                        throw new RuntimeException(COMMIT_BEHIND_REFUSAL);
                    }
                    return appendTransactionToWal(statements, instants, contexts);
                }
            }
        });
    }

    private AppendedRecord appendTransactionToWal(final List<String> statements,
                                                  final List<Instant> instants,
                                                  final List<WalStatementContext> contexts) {
        final AppendedRecord record;
        try {
            synchronized (walAppends) {
                // Each statement keeps how many records came between it and this one, which places it on replay.
                final List<WalStatementContext> placed = new ArrayList<WalStatementContext>();
                if (contexts != null) {
                    for (final WalStatementContext context : contexts) {
                        placed.add(context == null ? null : context.loggedAfter(walAppends.get()));
                    }
                }
                final long beside = publishReads(placed);
                record = appendedAt(wal.appendTransaction(statements, instants, placed), wal.rewrites());
                wal.noteBeside(beside);
                walAppends.incrementAndGet();
            }
        } catch (final IOException | RuntimeException e) {
            throw new RuntimeException("WAL append failed: " + e.getMessage(), e);
        }
        try {
            // A statement the log holds is one a restart's replay runs again, which a later statement's point may be
            // mapped through (see QueryExecutor.statementSequence).
            if (contexts != null) {
                for (final WalStatementContext context : contexts) {
                    final QueryHistory logged = context == null || context.getQueryId() == null ? null
                        : queryExecutor.getQueryHistoryTracker().getQueryById(context.getQueryId());
                    if (logged != null) {
                        logged.markLogged(context.getQueryId());
                    }
                }
            }
        } catch (final RuntimeException notMarked) {
            // The log holds the record; only a time-travel point named by the statement's ID is lost to a restart.
            logger.error("A logged statement could not be marked as one", notMarked);
        }
        txnsSinceCheckpoint.incrementAndGet();
        return record;
    }

    /** The record appended at a place in the log, as its transaction takes it back. */
    private AppendedRecord appendedAt(final long start, final long rewrites) {
        return new AppendedRecord() {
            @Override
            public void takeBack() {
                try {
                    wal.takeBack(start, rewrites);
                } catch (final IOException stands) {
                    // A checkpoint's marker leaves the record behind as well; until one of the two succeeds the log
                    // takes nothing more.
                    checkpointOwed.set(true);
                    throw new RuntimeException(stands.getMessage(), stands);
                }
            }
        };
    }

    /**
     * Recover state from the write-ahead log on startup: load the snapshot of the last checkpoint marker (if
     * any), then replay the committed transactions logged after it. Records before the last checkpoint are
     * already folded into that snapshot, so they are skipped — no double-apply.
     */
    private void replayWal() {
        final boolean securityWasEnabled = sessionContext.isSecurityEnabled();
        // A replayed USE ROLE or USE SECONDARY ROLES changes the context itself, not the replay's own settings.
        final String roleBefore = sessionContext.getCurrentRole();
        final Set<String> activeRolesBefore = sessionContext.getActiveRoles();
        // So does each logged session's user, database and schema, which the replay puts back statement by statement.
        final String userBefore = sessionContext.getCurrentUser();
        final String[] scopeBefore = catalog.currentSessionScope();
        try {
            final List<WalRecord> records = wal.readAll();
            // A record the log could not read before its end ends the replay there: what was committed after it is
            // not part of the state this engine starts with.
            for (final String setAside : wal.takeSetAside()) {
                walReplayFailures.add(new WalReplayFailure(-1, null, setAside));
            }
            int lastCheckpoint = -1;
            for (int i = 0; i < records.size(); i++) {
                if (records.get(i).getType() == WalRecordType.CHECKPOINT) {
                    lastCheckpoint = i;
                }
            }
            // The files a purge took off their stages since the checkpoint the recovery starts from go back for the
            // replayed loads to read.
            restoredPurgedFiles = purgedFileHold.restore(lastCheckpoint < 0 ? 0L
                : checkpointSequence(records.get(lastCheckpoint).getCheckpointRef()));
            if (lastCheckpoint < 0) {
                // No checkpoint keeps the built-in objects' creation: they were created when the engine that began
                // the log first started, which the log keeps.
                BuiltInObjects.stamp(catalog, wal.firstStart());
            }
            if (records.isEmpty()) {
                return;
            }
            replaying = true;
            taskScheduler.setRecovering(true);
            // The logged statements were authorized when they first ran; replaying them re-applies what was
            // committed, under whatever role and session happen to be current now.
            sessionContext.setSecurityEnabled(false);

            String fromCheckpoint = null;
            int start = 0;
            if (lastCheckpoint >= 0) {
                fromCheckpoint = records.get(lastCheckpoint).getCheckpointRef();
                restoreCheckpoint(fromCheckpoint);
                start = lastCheckpoint + 1;
            }
            recoveredCheckpoint = fromCheckpoint;
            recoveredRecords = records.size() - start;
            final long replayStart = checkpointRule.threadWork();

            // Each session of the log replays as a session of its own, so a SET, an ALTER SESSION, a USE or a USE ROLE
            // one session made is in force for that session's later statements and for no other session's; a
            // record from a log before v4 names no session and replays in the recovery's own. The sessions end
            // with the replay: the statements a former engine ran are not the new one's, so the session it starts
            // with holds none of their query IDs, history rows, variables or parameters.
            final int from = start;
            final int[] replayed = {0};
            final List<Long> replaySessions = new ArrayList<Long>();
            try {
                queryExecutor.runInOwnSession(new Runnable() {
                    @Override
                    public void run() {
                        final SessionSettings own = sessionContext.getBoundSettings();
                        final Map<String, SessionSettings> sessions = new HashMap<String, SessionSettings>();
                        replaySessions.add(Long.valueOf(sessionContext.getSessionNumber()));
                        try {
                            final List<WalRecord> transactions = new ArrayList<WalRecord>();
                            final List<Integer> logIndexes = new ArrayList<Integer>();
                            // The counter marks logged before each transaction record, and after the last.
                            final List<List<CounterMark>> marks = new ArrayList<List<CounterMark>>();
                            marks.add(new ArrayList<CounterMark>());
                            for (int i = from; i < records.size(); i++) {
                                // A refresh of a secondary database has its place among the transactions' records: a
                                // statement of a transaction that was open across it replays on its own side of it.
                                // So has a refresh of a dynamic table, and what a task's run left.
                                if (records.get(i).getType() == WalRecordType.TRANSACTION
                                        || records.get(i).getType() == WalRecordType.REPLICA_REFRESH
                                        || records.get(i).getType() == WalRecordType.DYNAMIC_TABLE_REFRESH
                                        || records.get(i).getType() == WalRecordType.RUN
                                        || records.get(i).getType() == WalRecordType.TAKEN_BACK) {
                                    transactions.add(records.get(i));
                                    logIndexes.add(Integer.valueOf(i));
                                    marks.add(new ArrayList<CounterMark>());
                                } else if (records.get(i).getType() == WalRecordType.COUNTERS) {
                                    marks.get(transactions.size()).addAll(records.get(i).getCounterMarks());
                                }
                            }
                            replayed[0] = replayInPlace(transactions, logIndexes, marks, own, sessions);
                        } finally {
                            for (final SessionSettings session : sessions.values()) {
                                replaySessions.add(Long.valueOf(session.getSessionNumber()));
                            }
                        }
                    }
                });
            } finally {
                checkpointRule.worked(checkpointRule.threadWork() - replayStart);
                for (final Long session : replaySessions) {
                    queryExecutor.getQueryHistoryTracker().forgetSession(session.longValue());
                }
            }
            if (!walReplayFailures.isEmpty()) {
                logger.error("Write-ahead log recovery rolled back {} of {} transaction(s) it could not re-apply;"
                    + " DatabaseEngine.getWalReplayFailures() lists them", walReplayFailures.size(), replayed[0]);
            }

            if (fromCheckpoint != null) {
                logger.info("Recovered from WAL checkpoint {} plus {} subsequent transaction(s)",
                    fromCheckpoint, replayed[0]);
            } else {
                logger.info("Recovered {} transaction(s) from the write-ahead log", replayed[0]);
            }
        } catch (final StoredSecretKeyException withoutKey) {
            throw withoutKey;
        } catch (final LaterLogException later) {
            throw new IllegalStateException("Cannot open the write-ahead log: " + later.getMessage(), later);
        } catch (final Exception e) {
            logger.error("Write-ahead log replay failed", e);
            walReplayFailures.add(new WalReplayFailure(-1, null, String.valueOf(e.getMessage())));
        } finally {
            if (replaying) {
                sessionContext.setSecurityEnabled(securityWasEnabled);
                sessionContext.setCurrentUser(userBefore);
                catalog.restoreSessionScope(scopeBefore);
                sessionContext.setCurrentRole(roleBefore);
                sessionContext.clearActiveRoles();
                for (final String role : activeRolesBefore) {
                    sessionContext.addActiveRole(role);
                }
            }
            replaying = false;
            taskScheduler.setRecovering(false);
            purgedFileHold.replayEnded();
        }
    }

    /** The sequence a checkpoint's reference names, or 0 for one that names none. */
    private static long checkpointSequence(final String ref) {
        if (ref == null || !ref.startsWith("cp-")) {
            return 0L;
        }
        try {
            return Long.parseLong(ref.substring("cp-".length()));
        } catch (final NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * Replays the logged transactions, each statement in the place it first ran (see {@link WalReplaySchedule}): a
     * transaction whose statements ran while other sessions committed has them run between those sessions' records,
     * inside its transaction, which commits when the replay reaches its own record. A transaction the replay cannot
     * re-apply is rolled back and listed among the replay's failures. The counter marks logged between two records
     * move their counters on where they were logged, before the statements placed there run.
     *
     * @return how many transaction records were replayed
     */
    private int replayInPlace(final List<WalRecord> transactions, final List<Integer> logIndexes,
                              final List<List<CounterMark>> marks,
                              final SessionSettings own, final Map<String, SessionSettings> sessions) {
        final WalReplaySchedule schedule = WalReplaySchedule.of(transactions);
        final Map<String, Long> open = new HashMap<String, Long>();
        final Set<Integer> failed = new HashSet<Integer>();
        final DynamicTableRefreshReplay refreshes = queryExecutor.dynamicTableRefreshReplay();
        refreshes.after(checkpointSeq);
        final Map<Integer, List<Integer>> looks = refreshLooks(transactions);
        final Map<Integer, ReplayedRefresh> looked = new HashMap<Integer, ReplayedRefresh>();
        int replayed = 0;
        for (int k = 0; k < transactions.size(); k++) {
            applyCounterMarks(marks.get(k));
            if (looks.containsKey(Integer.valueOf(k))) {
                for (final Integer refresh : looks.get(Integer.valueOf(k))) {
                    lookForRefresh(refreshes, transactions.get(refresh.intValue()).getRefresh(), refresh,
                        logIndexes.get(refresh.intValue()).intValue(), looked);
                }
            }
            for (final int[] early : schedule.runBefore(k)) {
                if (!failed.contains(Integer.valueOf(early[0]))) {
                    replayInTransaction(transactions.get(early[0]), early[0], early[1],
                        logIndexes.get(early[0]).intValue(), own, sessions, open, failed);
                }
            }
            final WalRecord rec = transactions.get(k);
            if (rec.getType() == WalRecordType.TAKEN_BACK) {
                continue;
            }
            if (rec.getType() == WalRecordType.REPLICA_REFRESH) {
                applyReplicaRefresh(rec);
                continue;
            }
            if (rec.getType() == WalRecordType.RUN) {
                applyRun(rec.getRun(), logIndexes.get(k).intValue());
                continue;
            }
            if (rec.getType() == WalRecordType.DYNAMIC_TABLE_REFRESH) {
                applyDynamicTableRefresh(refreshes, rec.getRefresh(), looked.remove(Integer.valueOf(k)),
                    logIndexes.get(k).intValue());
                continue;
            }
            replayed++;
            if (!schedule.isInterleaved(k)) {
                replayTransaction(rec.getStatements(), rec, logIndexes.get(k).intValue(), own, sessions);
                continue;
            }
            for (int j = 0; j < rec.getStatements().size(); j++) {
                if (!schedule.runsEarly(k, j) && !failed.contains(Integer.valueOf(k))) {
                    replayInTransaction(rec, k, j, logIndexes.get(k).intValue(), own, sessions, open, failed);
                }
            }
            if (!failed.contains(Integer.valueOf(k))) {
                commitReplayed(rec, k, logIndexes.get(k).intValue(), own, sessions, open, failed);
            }
        }
        applyCounterMarks(marks.get(transactions.size()));
        // A transaction the log holds no commit for cannot be open here; whatever is, the replay does not keep.
        for (final Long left : open.values()) {
            transactionManager.setCurrentTransaction(left);
            if (transactionManager.hasActiveTransaction()) {
                transactionManager.rollback();
            }
            transactionManager.setCurrentTransaction(null);
        }
        return replayed;
    }

    /**
     * Applies a refresh of a secondary database the log holds, from the file beside the log that keeps what the
     * refresh applied and the identities it gave: the primary's account is asked for nothing. One whose file cannot
     * be read, or whose database is not there, is listed among the replay's failures and leaves its database as it
     * was.
     */
    private void applyReplicaRefresh(final WalRecord refresh) {
        try {
            final AppliedRefresh applied = replicaFiles().read(refresh.getReplicaRef());
            replication.apply(refresh.getReplicaDatabase(), applied.copy(), applied.identities());
        } catch (final IOException | RuntimeException failed) {
            logger.error("WAL replay could not apply a refresh of database {}", refresh.getReplicaDatabase(), failed);
            walReplayFailures.add(new WalReplayFailure(-1, "ALTER DATABASE " + refresh.getReplicaDatabase()
                + " REFRESH", String.valueOf(failed.getMessage())));
        }
    }

    /**
     * Where the replay finds the inputs of each logged refresh of a dynamic table as the refresh read them: the
     * refreshes' positions among the replayed records, by the position of the record before which they looked. One
     * whose look a checkpoint left behind is looked at where it was published.
     */
    private static Map<Integer, List<Integer>> refreshLooks(final List<WalRecord> transactions) {
        final Map<Integer, List<Integer>> looks = new HashMap<Integer, List<Integer>>();
        for (int k = 0; k < transactions.size(); k++) {
            if (transactions.get(k).getType() == WalRecordType.DYNAMIC_TABLE_REFRESH) {
                final int at = k - transactions.get(k).getRefresh().getLag();
                final Integer place = Integer.valueOf(at < 0 ? k : at);
                List<Integer> there = looks.get(place);
                if (there == null) {
                    there = new ArrayList<Integer>();
                    looks.put(place, there);
                }
                there.add(Integer.valueOf(k));
            }
        }
        return looks;
    }

    /** Reads a logged refresh and takes its inputs as the replay holds them now. */
    private void lookForRefresh(final DynamicTableRefreshReplay refreshes, final LoggedRefreshRecord record,
                                final Integer position, final int logIndex,
                                final Map<Integer, ReplayedRefresh> looked) {
        try {
            final ReplayedRefresh refresh = refreshes.read(record.getRefresh());
            looked.put(position, refresh);
            refreshes.look(refresh, position.intValue() >= record.getLag());
        } catch (final IOException | RuntimeException unread) {
            logger.error("WAL replay could not read a refresh of a dynamic table", unread);
            looked.remove(position);
            walReplayFailures.add(new WalReplayFailure(logIndex, "ALTER DYNAMIC TABLE REFRESH",
                String.valueOf(unread.getMessage())));
        }
    }

    /**
     * Puts a logged refresh of a dynamic table back in place, from its record and the file beside the log that holds
     * its rows where it names one: the table's query is not run. One that cannot be put back is listed among the
     * replay's failures; its table keeps the rows it had, and its next refresh reads its query whole.
     */
    private void applyDynamicTableRefresh(final DynamicTableRefreshReplay refreshes, final LoggedRefreshRecord record,
                                          final ReplayedRefresh refresh, final int logIndex) {
        if (record.getRowsRef() != null) {
            namedRefreshFiles.add(record.getRowsRef());
        }
        if (refresh == null) {
            return;
        }
        final EngineConfig displaced = RunningEngine.enter(config);
        try {
            refreshes.apply(refresh, refreshFiles(), record.getRowsRef(), walReplayFailures.isEmpty());
        } catch (final IOException | RuntimeException failed) {
            logger.error("WAL replay could not put back a refresh of dynamic table {}", refresh.describe(), failed);
            walReplayFailures.add(new WalReplayFailure(logIndex, "ALTER DYNAMIC TABLE " + refresh.describe()
                + " REFRESH", String.valueOf(failed.getMessage())));
        } finally {
            RunningEngine.leave(displaced);
        }
    }

    /** The session a logged statement ran in, or the empty name for one from a log that names none. */
    private static String replaySessionOf(final WalStatementContext context) {
        return context == null || context.getSession() == null ? "" : context.getSession();
    }

    /**
     * Replays one statement of an interleaved transaction in its session's open transaction, beginning it when the
     * statement is the transaction's first. A statement that fails rolls its transaction back.
     */
    private void replayInTransaction(final WalRecord rec, final int position, final int index, final int logIndex,
                                     final SessionSettings own, final Map<String, SessionSettings> sessions,
                                     final Map<String, Long> open, final Set<Integer> failed) {
        final WalStatementContext context = rec.getStatementContext(index);
        final String session = replaySessionOf(context);
        String running = rec.getStatements().get(index);
        StatementClock.setReplay(true);
        try {
            enterReplayContext(context, own, sessions);
            transactionManager.setCurrentTransaction(open.get(session));
            if (!transactionManager.hasActiveTransaction()) {
                final String statement = running;
                running = "BEGIN";
                execute(running);
                open.put(session, transactionManager.getCurrentTransactionId());
                running = statement;
            }
            queryExecutor.setNextStatementInstant(rec.getStatementInstant(index));
            replayStatement(running, context);
            open.put(session, transactionManager.getCurrentTransactionId());
        } catch (final Exception e) {
            replayedTransactionFailed(position, logIndex, running, e, session, open, failed);
        } finally {
            transactionManager.setCurrentTransaction(null);
            StatementClock.setReplay(false);
        }
    }

    /** Commits an interleaved transaction when the replay reaches its own record. */
    private void commitReplayed(final WalRecord rec, final int position, final int logIndex,
                                final SessionSettings own, final Map<String, SessionSettings> sessions,
                                final Map<String, Long> open, final Set<Integer> failed) {
        final WalStatementContext context = rec.getStatementContext(0);
        final String session = replaySessionOf(context);
        try {
            enterReplayContext(context, own, sessions);
            transactionManager.setCurrentTransaction(open.get(session));
            execute("COMMIT");
            open.remove(session);
        } catch (final Exception e) {
            replayedTransactionFailed(position, logIndex, "COMMIT", e, session, open, failed);
        } finally {
            transactionManager.setCurrentTransaction(null);
        }
    }

    /** Lists an interleaved transaction the replay could not re-apply and rolls it back. */
    private void replayedTransactionFailed(final int position, final int logIndex, final String running,
                                           final Exception cause, final String session,
                                           final Map<String, Long> open, final Set<Integer> failed) {
        logger.error("WAL replay failed for a transaction; rolling it back", cause);
        walReplayFailures.add(new WalReplayFailure(logIndex, running, String.valueOf(cause.getMessage())));
        failed.add(Integer.valueOf(position));
        transactionManager.setCurrentTransaction(open.remove(session));
        if (transactionManager.hasActiveTransaction()) {
            try {
                execute("ROLLBACK");
            } catch (final Exception ignored) {
                // best-effort — a failed replay must not abort recovery of the remaining records
            }
        }
    }

    /**
     * Puts a logged statement's context back before it replays: its session's own settings — variables, parameters,
     * roles, query IDs — its user, roles, database and schema, and the variables and parameters the session held when
     * the statement first ran, which a session set before a checkpoint, or was given when it opened, has nowhere else.
     * A statement from a log before v4 carries none and replays in the recovery's own session.
     */
    private void enterReplayContext(final WalStatementContext context, final SessionSettings own,
                                    final Map<String, SessionSettings> sessions) {
        if (context == null) {
            sessionContext.bindSettings(own);
            queryExecutor.getResultCache().beginSessionScope(String.valueOf(own.getSessionNumber()));
            return;
        }
        SessionSettings settings = sessions.get(context.getSession());
        if (settings == null) {
            settings = new SessionSettings();
            sessions.put(context.getSession(), settings);
        }
        sessionContext.bindSettings(settings);
        queryExecutor.getResultCache().beginSessionScope(String.valueOf(settings.getSessionNumber()));
        sessionContext.setCurrentUser(context.getUser());
        sessionContext.clearActiveRoles();
        sessionContext.setCurrentRole(context.getRole());
        for (final String role : context.getActiveRoles()) {
            sessionContext.addActiveRole(role);
        }
        catalog.beginSessionScope(context.getDatabase(), context.getSchema());
        if (context.carriesSessionState()) {
            sessionContext.restoreSessionState(context.getParameters(), context.getVariables(),
                context.getUnkeptParameters(), context.getUnkeptVariables(), context.getDecfloatVariables(),
                context.getVariablePrecisions());
        }
    }

    /**
     * Replays one logged statement, handing it the values it first drew from counters, and lets the query ID it first
     * answered with name what it answers now (see {@code QueryResultCache.alias}).
     */
    private void replayStatement(final String sql, final WalStatementContext context) {
        if (context != null) {
            namedRefreshFiles.addAll(RecordedReads.filesOf(context.getAnswers()));
        }
        StatementDraws.beginReplay(context == null ? Collections.<CounterDraw>emptyList() : context.getDraws());
        StatementResults.beginReplay(context == null ? Collections.<RecordedResult>emptyList() : context.getResults());
        StatementAnswers.beginReplay(context == null
            ? Collections.<String, List<String>>emptyMap() : context.getAnswers());
        // Work the statement ran in sessions of their own that the log keeps in records of their own has replayed in
        // their places already.
        queryExecutor.replayRunsLoggedApart(context != null && context.isRunsLoggedApart());
        // The log holds each transaction's statements together, so a replayed one commits when its record says:
        // an ALTER SESSION SET AUTOCOMMIT it replays reaches this statement only.
        transactionManager.beginSessionAutoCommit(true);
        final List<String> inTask = context == null ? null : context.getAnswers().get(IN_TASK);
        if (inTask != null) {
            taskScheduler.enterReplayedTask(inTask.get(0), context.getAnswers().get(IN_TASK_CONFIG).get(0));
        }
        try {
            execute(sql);
        } finally {
            if (inTask != null) {
                taskScheduler.leaveReplayedTask();
            }
            transactionManager.clearSessionAutoCommit();
            queryExecutor.replayRunsLoggedApart(false);
            StatementDraws.endReplay();
            StatementResults.endReplay();
            StatementAnswers.endReplay();
        }
        if (context != null && context.getQueryId() != null) {
            final String replayedId = queryExecutor.getResultCache().getLastQueryId();
            queryExecutor.getResultCache().alias(context.getQueryId(), replayedId);
            // A later statement, replayed or run after the restart, naming the first run's query ID as a time-travel
            // point names this replay of it, placed by the order the snapshots were taken in.
            final QueryHistory replayed = queryExecutor.getQueryHistoryTracker().getQueryById(replayedId);
            queryExecutor.getQueryHistoryTracker().anchor(context.getQueryId(), replayed);
            // The log still holds the statement under its first ID, which a point read after the restart maps
            // through on the next one.
            if (replayed != null) {
                replayed.markLogged(context.getQueryId());
            }
        }
    }

    /** Re-execute one committed transaction's statements. A single-statement record replays as an autocommit
     *  statement; a multi-statement record replays inside a BEGIN…COMMIT, exactly as it was committed. */
    /**
     * Re-execute one logged transaction. Each statement is given back the instant it originally ran at,
     * so a replayed {@code CURRENT_TIMESTAMP} resolves to the value the row was written with instead of
     * to the recovery time. A record from a pre-v3 log carries no instant and replays at the wall clock,
     * which is what it did before.
     */
    private void replayTransaction(final List<String> statements, final WalRecord record, final int index,
                                   final SessionSettings own, final Map<String, SessionSettings> sessions) {
        // While replaying, a procedural block's inner statements must NOT advance the clock —
        // the log recorded one instant per outer statement, and replay keeps it.
        StatementClock.setReplay(true);
        String running = null;
        try {
            if (statements.size() == 1) {
                enterReplayContext(record.getStatementContext(0), own, sessions);
                queryExecutor.setNextStatementInstant(record.getStatementInstant(0));
                running = statements.get(0);
                replayStatement(running, record.getStatementContext(0));
                return;
            }
            enterReplayContext(record.getStatementContext(0), own, sessions);
            running = "BEGIN";
            execute(running);
            for (int i = 0; i < statements.size(); i++) {
                enterReplayContext(record.getStatementContext(i), own, sessions);
                queryExecutor.setNextStatementInstant(record.getStatementInstant(i));
                running = statements.get(i);
                replayStatement(running, record.getStatementContext(i));
            }
            running = "COMMIT";
            execute(running);
        } catch (final Exception e) {
            logger.error("WAL replay failed for a transaction; rolling it back", e);
            walReplayFailures.add(new WalReplayFailure(index, running, String.valueOf(e.getMessage())));
            if (transactionManager.hasActiveTransaction()) {
                try {
                    execute("ROLLBACK");
                } catch (final Exception ignored) {
                    // best-effort — a failed replay must not abort recovery of the remaining records
                }
            }
        } finally {
            StatementClock.setReplay(false);
        }
    }

    /**
     * Restores the snapshot a checkpoint marker names. A snapshot that cannot be read is a recovery failure, which
     * {@link #getWalReplayFailures()} lists and {@code durability.walReplayStrict} refuses to start over, and it is kept
     * on disk whatever later checkpoints are written: the log no longer holds what it folded in, so it is the only
     * copy there is.
     */
    private void restoreCheckpoint(final String checkpointRef) {
        try {
            final Path dir = checkpointDir().resolve(checkpointRef);
            persistenceManager.restoreCheckpoint(checkpoints(), dir, checkpointSequence(checkpointRef), catalog,
                storageEngine);
            checkpointRule.checkpointed(sizeOf(dir));
            logger.info("Restored WAL checkpoint snapshot {}", checkpointRef);
        } catch (final StoredSecretKeyException withoutKey) {
            throw withoutKey;
        } catch (final Exception e) {
            logger.error("Failed to restore WAL checkpoint {}", checkpointRef, e);
            unreadableCheckpoints.add(checkpointRef);
            walReplayFailures.add(new WalReplayFailure(-1, null, "The checkpoint snapshot " + checkpointRef
                + " could not be restored: " + e.getMessage()));
        }
    }

    /**
     * Record a committed mutating statement for the write-ahead log. With an active transaction the statement
     * is buffered into it and logged atomically when that transaction commits (covers autocommit DML and
     * explicit BEGIN…COMMIT blocks); without one (e.g. a DDL/USE that starts no transaction) it is appended
     * immediately as a one-statement record. Reads and transaction-control statements are not logged.
     */
    /** This engine's run, telling its sessions' log records apart from another run's in one log. */
    private final String lifetime = UUID.randomUUID().toString();

    /** What the calling thread's outermost statement started under (see {@link #beginWalStatement}). */
    private final ThreadLocal<WalStatementContext> walStatementStart = new EngineThreadLocal<WalStatementContext>();

    /** How many statements the calling thread is running through {@link #execute}, one inside the other. */
    private final ThreadLocal<Integer> statementDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return Integer.valueOf(0);
        }
    };

    /**
     * How many statements the calling thread issues on behalf of a statement another thread runs and holds the engine
     * for (see {@link #beginLentStatement}).
     */
    private final ThreadLocal<Integer> lentDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return Integer.valueOf(0);
        }
    };

    /**
     * Set once the engine has shut down, holding the engine: a statement or a scheduled run that waited for the engine
     * while it shut down finds it set when its turn comes, and does not run on an engine whose log is closed and whose
     * last save is written.
     */
    private volatile boolean stopped;

    /** Set while the calling thread runs lent statements in the lender's session, which it unbinds as they end. */
    private final ThreadLocal<Boolean> lentBound = new ThreadLocal<Boolean>();

    /** The handler's run the calling thread's lent statements were admitted into, which it leaves as they end. */
    private final ThreadLocal<HandlerCall> lentInto = new ThreadLocal<HandlerCall>();

    /** How many task, alert or pipe runs the calling thread has open, a graph's child inside its parent. */
    private final ThreadLocal<Integer> ownSessionDepth = new ThreadLocal<Integer>() {
        @Override
        protected Integer initialValue() {
            return Integer.valueOf(0);
        }
    };

    /** The text of the calling thread's outermost statement. */
    private final ThreadLocal<String> outermostStatement = new ThreadLocal<String>();

    /** Set while the calling thread's run is the schedule's refresh of a dynamic table, logged as what it publishes. */
    private final ThreadLocal<Boolean> refreshesAsPublished = new ThreadLocal<Boolean>();

    /** Set once the calling thread's statement logged a refresh as what it published: the log needs no statement. */
    private final ThreadLocal<Boolean> refreshLogged = new ThreadLocal<Boolean>();

    /** Set while the calling thread's task run or alert evaluation logs its own statements. */
    private final ThreadLocal<RunLogging> runLogging = new ThreadLocal<RunLogging>();

    /** Set once a run the calling thread's statement started has logged itself. */
    private final ThreadLocal<Boolean> runsLogged = new ThreadLocal<Boolean>();

    /** How many runs and statements have applied work that waits for a checkpoint to keep it. */
    private final AtomicInteger unloggedWork = new AtomicInteger();

    /** The files beside the log the replay met in the records of refreshes. */
    private final Set<String> namedRefreshFiles = new HashSet<String>();

    /** Whether the calling thread's statement started a run whose work is not in the write-ahead log. */
    private final ThreadLocal<Boolean> runCheckpointDue = new ThreadLocal<Boolean>();

    /**
     * Whether a checkpoint is owed that no statement still running waits for: owed by a statement or a run that has
     * ended, or by a transaction whose record the log holds although it did not apply. It stays owed until a
     * checkpoint is written, whichever session's statement end writes it: one skipped while a transaction is open is
     * written once none is.
     */
    private final AtomicBoolean checkpointOwed = new AtomicBoolean();

    /**
     * Whether work is applied that the write-ahead log does not hold: a statement that ran outside any transaction
     * applies before it is logged, and its append failed. A restart would come back without that work, so no statement
     * runs until a checkpoint, which holds all that is applied, has been written, and no transaction commits.
     */
    private final AtomicBoolean logBehind = new AtomicBoolean();

    /** From when on, by the clock of {@link System#nanoTime}, a read tries a checkpoint while the log is behind. */
    private volatile long behindReadsTry;

    /**
     * The log did not take work that is applied. Called holding {@link #walAppends}, so that no record appended by
     * another session after the failure rests on that work.
     */
    private void fallBehind() {
        if (logBehind.compareAndSet(false, true)) {
            behindReadsTry = System.nanoTime();
        }
        checkpointOwed.set(true);
    }

    /** Refuses a record of applied work that would follow work the log does not hold. */
    private void requireLogWhole() throws IOException {
        if (logBehind.get()) {
            throw new IOException("the log does not hold work applied before it");
        }
    }

    /**
     * The transactions a statement that owes a checkpoint ran in, which the checkpoint waits for: their own writes are
     * not the checkpoint's until they end. A transaction moves between threads with its session, so the debt goes
     * with it rather than with the thread the statement ran on.
     */
    private final List<Transaction> owingTransactions = new ArrayList<Transaction>();

    /** The checkpoints whose snapshot recovery could not read, which no later checkpoint deletes. */
    private final Set<String> unreadableCheckpoints = ConcurrentHashMap.newKeySet();

    /**
     * Whether a statement the calling thread's outermost statement ran committed work in a session of its own that the
     * write-ahead log keeps in a record of its own (see {@link #logRunApart}).
     */
    private final ThreadLocal<Boolean> runsLoggedApart = new ThreadLocal<Boolean>();
    /** Where the thread's processor time stood when its outermost statement began, on an engine with a log. */
    private final ThreadLocal<Long> statementWorkStart = new ThreadLocal<Long>();
    /** Set once the thread's outermost statement has given the log, or its transaction's record, something to keep. */
    private final ThreadLocal<Boolean> statementLogged = new ThreadLocal<Boolean>();

    /**
     * A task's, an alert's or a pipe's run is over. The run executed its statements below the layer that writes
     * the write-ahead log, in a session of its own, so the log holds neither what it changed nor its row of run
     * history; a checkpoint keeps both. A run the schedule started is checkpointed here, on the scheduler's
     * thread; one a statement started — EXECUTE TASK, EXECUTE ALERT — when that statement ends, so a recovery
     * starts after the run and does not run its body a second time.
     */
    /**
     * A statement of a task's or an alert's run ends as an outermost statement does for the language runtimes: what a
     * handler left in a runtime's thread state is put back, so the scheduler thread's next statement starts clean. A
     * run inside a statement — EXECUTE TASK — leaves that to the statement's own end.
     */
    /** The transaction that outlives the running statement, or null where the statement commits alone. */
    private Transaction lastingTransaction() {
        return transactionManager.isLastingTransaction() ? transactionManager.getCurrentTransaction() : null;
    }

    private void scheduledStatementEnded() {
        final RunLogging logging = runLogging.get();
        if (statementDepth.get().intValue() == 0 || logging != null && logging.ownThread) {
            UdfRuntimes.statementEnded();
            queryExecutor.releaseThreadCaches();
            streamManager.endImmediateStatement(storageEngine, lastingTransaction());
        }
    }

    private void runCompleted(final boolean keptByLog) {
        if (wal == null || replaying) {
            return;
        }
        if (keptByLog) {
            if (statementDepth.get().intValue() == 0) {
                // On the scheduler's thread, where no statement's end looks.
                maybeAutoCheckpoint();
                payOwedCheckpoint();
            }
            return;
        }
        if (statementDepth.get().intValue() > 0) {
            oweAtStatementEnd();
            return;
        }
        if (Boolean.TRUE.equals(refreshesAsPublished.get())) {
            // The schedule's refresh of a dynamic table is in the log as what it published.
            refreshesAsPublished.remove();
            markUnloggedDraws(StatementDraws.endRecording(), false);
            CheckpointDebt.settle();
            logRebinds();
            if (CheckpointDebt.settleUnlogged()) {
                checkpointOwed.set(true);
            }
            maybeAutoCheckpoint();
            payOwedCheckpoint();
            return;
        }
        checkpointOwed.set(true);
        payOwedCheckpoint();
    }

    /**
     * A task's run or an alert's evaluation begins on this thread. Where the engine keeps a log, each statement of it
     * that the log keeps goes there in a record of its own as it commits, as a procedure's do, so that a restart runs
     * those statements again and not the task.
     *
     * @return what {@link #endRunLogging} puts back, or null where the run's statements are not logged so
     */
    private RunLogging beginRunLogging() {
        if (wal == null || replaying || logBehind.get() || runsLent()) {
            return null;
        }
        final RunLogging logging = new RunLogging();
        logging.ownThread = statementDepth.get().intValue() == 0;
        if (!logging.ownThread && (walStatementStart.get() == null || !StatementResults.isRecording())) {
            return null;
        }
        logging.owed = CheckpointDebt.settle();
        logging.owedUnlogged = CheckpointDebt.settleUnlogged();
        if (logging.ownThread) {
            // As if a statement carried the run: what a handler of it sends is no statement of its own to the log.
            statementDepth.set(Integer.valueOf(1));
            beginWalStatement();
        } else {
            logging.draws = StatementDraws.beginApart();
            logging.results = StatementResults.beginApart();
            logging.answers = StatementAnswers.beginApart();
        }
        logging.request = ScriptedRequest.beginRun();
        runLogging.set(logging);
        return logging;
    }

    /**
     * The run {@link #beginRunLogging} was called for has ended.
     *
     * @return whether the log holds all it did: false where a statement of it owes a checkpoint
     */
    private boolean endRunLogging(final RunLogging logging) {
        runLogging.remove();
        ScriptedRequest.endRun(logging.request);
        CheckpointDebt.settle();
        logRebinds();
        final boolean owes = CheckpointDebt.settleUnlogged();
        if (logging.owed) {
            CheckpointDebt.owe();
        }
        if (logging.owedUnlogged) {
            CheckpointDebt.oweUnlogged();
        }
        if (logging.ownThread) {
            endWalStatement();
            statementDepth.set(Integer.valueOf(0));
            return !owes;
        }
        // The statement around the run is logged without the run, or not at all.
        runsLogged.set(Boolean.TRUE);
        runsLoggedApart.set(Boolean.TRUE);
        final List<CounterDraw> drawn = StatementDraws.endApart(logging.draws);
        StatementResults.endApart(logging.results);
        queryExecutor.recordedReads().discard(StatementAnswers.endApart(logging.answers));
        markUnloggedDraws(drawn, false);
        // A block or a CALL the log keeps as one record comes after the run in the log, with what it committed before
        // the run too: a checkpoint keeps what the run read of that.
        return !owes && (logging.request != null || queryExecutor.runsTaskOrAlert(outermostStatement.get()));
    }

    /**
     * Whether what a run leaves in its task's or its alert's history goes to the log: where its statements do, and
     * where no statement carries it whose replay would run it again.
     */
    private boolean logsWhatRunsLeave() {
        if (wal == null || replaying || runsLent()) {
            return false;
        }
        return ownSessionDepth.get().intValue() > 0 ? runLogging.get() != null
            : statementDepth.get().intValue() == 0 || Boolean.TRUE.equals(runsLogged.get());
    }

    /** Logs what a run left. A log that does not take it leaves the engine behind it (see {@link #logBehind}). */
    private void logRun(final LoggedRun left) {
        try {
            synchronized (walAppends) {
                try {
                    requireLogWhole();
                    wal.appendRun(left.toBytes());
                } catch (final IOException | RuntimeException notLogged) {
                    fallBehind();
                    throw notLogged;
                }
                walAppends.incrementAndGet();
            }
            txnsSinceCheckpoint.incrementAndGet();
        } catch (final IOException | RuntimeException notLogged) {
            logger.error("WAL append of a run of {}.{}.{} failed", left.database, left.schema, left.name, notLogged);
        }
    }

    /** Puts what a logged run left in place, during the replay: its statements have replayed for themselves. */
    private void applyRun(final byte[] logged, final int logIndex) {
        String named = "a task's run";
        try {
            final LoggedRun left = LoggedRun.of(logged);
            named = (left.ofAlert ? "EXECUTE ALERT " : "EXECUTE TASK ")
                + QualifiedName.key(left.database, left.schema, left.name);
            final Schema schema = replayedSchema(left.database, left.schema);
            if (left.ofAlert) {
                final Alert alert = schema.getAlertExact(left.name);
                alert.recordExecution(RunSnapshots.read(left.evaluation));
                alert.setState(left.started ? AlertState.STARTED : AlertState.SUSPENDED);
                alert.setWasAutoSuspended(left.wasAutoSuspended);
                return;
            }
            final Task task = schema.getTaskExact(left.name);
            if (left.run != null) {
                task.recordExecution(RunSnapshots.read(left.run));
            }
            final List<TaskExecution> runs = task.getExecutionHistory();
            if (left.lastRunSuspended && !runs.isEmpty()) {
                runs.get(runs.size() - 1).suspending(true);
            }
            task.setLastReturnValue(left.returnValue);
            task.restoreFailedGraphRuns(left.failedGraphRuns);
            task.setState(left.started ? TaskState.STARTED : TaskState.SUSPENDED);
        } catch (final IOException | RuntimeException failed) {
            logger.error("WAL replay could not put back what {} left", named, failed);
            walReplayFailures.add(new WalReplayFailure(logIndex, named, String.valueOf(failed.getMessage())));
        }
    }

    /** The calling thread's statement owes a checkpoint once it ends. */
    private void oweAtStatementEnd() {
        if (!Boolean.TRUE.equals(runCheckpointDue.get())) {
            runCheckpointDue.set(Boolean.TRUE);
            unloggedWork.incrementAndGet();
        }
    }

    /** Where the refreshes of dynamic tables go (see {@link DynamicTableLogSink}). */
    private DynamicTableLogSink refreshLogSink() {
        return new DynamicTableLogSink() {
            @Override
            public boolean logsRefreshes() {
                if (wal == null || replaying || logBehind.get() || runsLent() || ScriptedRequest.active()) {
                    return false;
                }
                if (statementDepth.get().intValue() == 0) {
                    if (ownSessionDepth.get().intValue() != 1
                            || RefreshTriggers.current() != RefreshTrigger.SCHEDULED) {
                        return false;
                    }
                    refreshesAsPublished.set(Boolean.TRUE);
                    StatementDraws.beginRecording();
                    return true;
                }
                return statementDepth.get().intValue() == 1 && ownSessionDepth.get().intValue() == 0
                    && walStatementStart.get() != null && LoneRefreshRequest.candidate(outermostStatement.get());
            }

            @Override
            public long position() {
                return walAppends.get();
            }

            @Override
            public long checkpoint() {
                return checkpointSeq;
            }

            @Override
            public boolean holdsAll() {
                synchronized (owingTransactions) {
                    return !checkpointOwed.get() && !logBehind.get() && unloggedWork.get() == 0
                        && owingTransactions.isEmpty();
                }
            }

            @Override
            public void requireOpen() {
                if (stopped) {
                    throw new IllegalStateException(SHUT_DOWN_REFUSAL);
                }
            }

            @Override
            public RefreshRowsFiles files() {
                return refreshFiles();
            }

            @Override
            public void append(final byte[] refresh, final Path rows, final long lookedAt) {
                logDynamicTableRefresh(refresh, rows, lookedAt);
            }
        };
    }

    /**
     * Logs a refresh of a dynamic table that has just been put in place. A log that does not take it leaves the engine
     * ahead of it, as one that does not take a statement does (see {@link #appendApplied}): a checkpoint written now
     * holds the refresh instead.
     */
    private void logDynamicTableRefresh(final byte[] refresh, final Path rows, final long lookedAt) {
        try {
            // What the refresh drew from a sequence is marked before the rows that hold it are.
            markUnloggedDraws(StatementDraws.endRecording(), false);
            StatementDraws.beginRecording();
            synchronized (walAppends) {
                try {
                    requireLogWhole();
                    final long beside = rows == null ? 0L : Files.size(rows);
                    final String ref = rows == null ? null : refreshFiles().publish(rows);
                    wal.appendDynamicTableRefresh(new LoggedRefreshRecord((int) (walAppends.get() - lookedAt), refresh,
                        ref));
                    wal.noteBeside(beside);
                } catch (final IOException | RuntimeException notLogged) {
                    fallBehind();
                    throw notLogged;
                }
                walAppends.incrementAndGet();
            }
            txnsSinceCheckpoint.incrementAndGet();
        } catch (final IOException | RuntimeException notLogged) {
            synchronized (walAppends) {
                fallBehind();
            }
            if (!transactionManager.isLastingTransaction()) {
                checkpoint();
            }
            if (logBehind.get()) {
                throw new RuntimeException("WAL append failed: " + notLogged.getMessage() + STANDS_UNLOGGED, notLogged);
            }
        }
        refreshLogged.set(Boolean.TRUE);
    }

    /** How the reads of a statement go to the log with it (see {@link RecordedReads}). */
    private ReadsLog readsLog() {
        return new ReadsLog() {
            @Override
            public boolean logsStatement() {
                final String outermost = outermostStatement.get();
                return wal != null && !replaying && walStatementStart.get() != null && !ScriptedRequest.active()
                    && outermost != null && isLoggableStatement(outermost);
            }

            @Override
            public RefreshRowsFiles files() {
                return refreshFiles();
            }

            @Override
            public List<CounterMark> marksOf(final List<CounterDraw> draws) {
                final List<CounterMark> marks = marksOfDraws(draws);
                return marks == null ? Collections.<CounterMark>emptyList() : marks;
            }

            @Override
            public void advance(final List<CounterMark> marks) {
                applyCounterMarks(marks);
            }
        };
    }

    /** Lets the files go that hold what a statement read, once the transaction that holds the statement rolls back. */
    private void letReadsGoOnRollback(final WalStatementContext context) {
        if (context == null || RecordedReads.filesOf(context.getAnswers()).isEmpty()) {
            return;
        }
        transactionManager.getCurrentTransaction().onOutcome(new DataHeldOutcome() {
            @Override
            public void committed() {
                // The record names them.
            }

            @Override
            public void rolledBack() {
                queryExecutor.recordedReads().discard(context.getAnswers());
            }
        });
    }

    /** Gives the files that hold what a transaction's statements read their names, which its record is to hold. */
    private long publishReads(final List<WalStatementContext> contexts) throws IOException {
        long beside = 0L;
        for (final WalStatementContext context : contexts) {
            if (context != null) {
                for (final String ref : RecordedReads.filesOf(context.getAnswers())) {
                    beside += refreshFiles().publishNamed(ref);
                }
            }
        }
        return beside;
    }

    /** Where the rows of larger refreshes of dynamic tables, and longer reads of statements, lie beside the log. */
    private RefreshRowsFiles refreshFiles() {
        return new RefreshRowsFiles(walDataDir().resolve("wal-refreshes"));
    }

    /**
     * A sequence never hands a value out twice, and a value it handed out stays drawn whatever becomes of the
     * statement that drew it: a ROLLBACK and a statement's failure undo none (documented); an IDENTITY column, which
     * the account draws from a sequence of its own, keeps its values the same way. A draw no record of the log carries
     * for certain - one of a statement that failed, one of a statement the log leaves out though it drew (a read of a
     * view or a function that draws), and one of a statement kept inside a transaction, which may yet roll back or be
     * ended by a shutdown or a crash - is marked in the log at once, before the statement's client sees it: where each
     * counter it drew from stands now (see {@link CounterMark}). A checkpoint owed until the transaction ended, as
     * before, was never paid by a transaction a shutdown or a crash ended, and a restart handed its values out again.
     *
     * @param drawn  what the statement drew
     * @param logged whether the log keeps the statement
     */
    private void markUnloggedDraws(final List<CounterDraw> drawn, final boolean logged) {
        if (wal == null || replaying || logged && !transactionManager.isLastingTransaction()) {
            return;
        }
        final List<CounterMark> marks = marksOfDraws(drawn);
        if (marks == null) {
            return;
        }
        try {
            wal.appendCounters(marks);
        } catch (final IOException e) {
            throw new RuntimeException("WAL append failed: " + e.getMessage(), e);
        }
    }

    /** Where the counters some draws came from stand, or null where they came from none. */
    private List<CounterMark> marksOfDraws(final List<CounterDraw> drawn) {
        final Set<String> sequences = new HashSet<String>();
        final Set<String> identities = new HashSet<String>();
        for (final CounterDraw draw : drawn) {
            final String counter = draw.getCounter();
            if (counter.startsWith(Sequence.COUNTER_PREFIX)) {
                sequences.add(counter.substring(Sequence.COUNTER_PREFIX.length()));
            } else if (counter.startsWith(Table.IDENTITY_COUNTER_PREFIX)) {
                identities.add(counter.substring(Table.IDENTITY_COUNTER_PREFIX.length()));
            }
        }
        return sequences.isEmpty() && identities.isEmpty() ? null : counterMarks(sequences, identities);
    }

    /**
     * Where the sequences and the permanent tables' IDENTITY columns of these names stand, in every schema: a draw
     * names its counter by the object's name alone, and marking a same-named one elsewhere at its own place is
     * harmless.
     */
    private List<CounterMark> counterMarks(final Set<String> sequences, final Set<String> identities) {
        final List<CounterMark> marks = new ArrayList<CounterMark>();
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final String name : sequences) {
                    if (schema.hasSequenceExact(name)) {
                        marks.add(new CounterMark(CounterMark.SEQUENCE, database.getName(), schema.getName(), name,
                            schema.getSequenceExact(name).peekNextValue()));
                    }
                }
                if (identities.isEmpty()) {
                    continue;
                }
                for (final Table table : schema.getTables()) {
                    final Long next = table.getNextIdentityValue();
                    if (identities.contains(table.getName()) && !table.isTemporary() && next != null) {
                        marks.add(new CounterMark(CounterMark.IDENTITY, database.getName(), schema.getName(),
                            table.getName(), next.longValue()));
                    }
                }
            }
        }
        return marks;
    }

    /**
     * Moves the counters a {@link WalRecordType#COUNTERS} record marks at least as far as it marks them, during the
     * replay: a counter whose object is gone, or held only by a temporary table, is passed over.
     */
    private void applyCounterMarks(final List<CounterMark> marks) {
        for (final CounterMark mark : marks) {
            final Schema schema = replayedSchema(mark.getDatabase(), mark.getSchema());
            if (schema == null) {
                continue;
            }
            if (CounterMark.SEQUENCE.equals(mark.getKind())) {
                if (schema.hasSequenceExact(mark.getName())) {
                    schema.getSequenceExact(mark.getName()).advanceTo(mark.getNext());
                }
                continue;
            }
            for (final Table table : schema.getTables()) {
                if (table.getName().equals(mark.getName()) && !table.isTemporary()) {
                    table.advanceIdentityTo(mark.getNext());
                }
            }
        }
    }

    /** The schema of exactly these canonical names, or null. */
    private Schema replayedSchema(final String databaseName, final String schemaName) {
        for (final Database database : catalog.getAllDatabases()) {
            if (database.getName().equals(databaseName)) {
                for (final Schema schema : database.getAllSchemas()) {
                    if (schema.getName().equals(schemaName)) {
                        return schema;
                    }
                }
            }
        }
        return null;
    }

    /**
     * The checkpoint a statement owes for a run it started, or for what it read that a replay cannot read again. While
     * its session holds a transaction open the debt waits for that transaction to end, on whichever thread its session
     * ends it: the transaction's own writes are not the checkpoint's yet. Then any owed checkpoint is written, unless
     * the calling thread's session holds a transaction open; one skipped because another session's transaction holds
     * logged statements stays owed (see {@link #checkpointOwed}).
     */
    private void checkpointAfterRun() {
        if (Boolean.TRUE.equals(runCheckpointDue.get())) {
            runCheckpointDue.remove();
            unloggedWork.decrementAndGet();
            if (wal != null && !replaying) {
                final Transaction open = transactionManager.isLastingTransaction()
                    ? transactionManager.getCurrentTransaction() : null;
                if (open != null) {
                    synchronized (owingTransactions) {
                        if (!owingTransactions.contains(open)) {
                            owingTransactions.add(open);
                        }
                    }
                } else {
                    checkpointOwed.set(true);
                }
            }
        }
        payOwedCheckpoint();
    }

    /**
     * Writes the checkpoint owed, when one is and the calling thread's session holds no transaction open: a debt a
     * transaction kept falls due once the transaction has ended, committed or rolled back alike, since the run that owed
     * it committed its work in a session of its own.
     */
    private void payOwedCheckpoint() {
        if (wal == null || replaying) {
            return;
        }
        synchronized (owingTransactions) {
            final Iterator<Transaction> waiting = owingTransactions.iterator();
            while (waiting.hasNext()) {
                if (waiting.next().getState() != TransactionState.ACTIVE) {
                    waiting.remove();
                    checkpointOwed.set(true);
                }
            }
        }
        if (checkpointOwed.get() && !transactionManager.isLastingTransaction()) {
            checkpoint(true);
        }
    }

    /**
     * Notes what an outermost statement starts under — its session, user, roles, database and schema, variables and
     * parameters — and starts recording what it draws from counters and reads by RESULT_SCAN, for its write-ahead log
     * record (see {@link WalStatementContext}).
     */
    private void beginWalStatement() {
        if (wal == null || replaying || statementDepth.get().intValue() != 1) {
            return;
        }
        refreshLogged.remove();
        runsLogged.remove();
        walStatementStart.set(new WalStatementContext(lifetime + ":" + sessionContext.getSessionNumber(),
            sessionContext.getCurrentUser(), sessionContext.getCurrentRole(),
            new ArrayList<String>(sessionContext.getActiveRoles()), catalog.heldDatabaseName(),
            catalog.heldSchemaName(), null, Collections.<CounterDraw>emptyList(),
            sessionContext.getAllSessionVariables(), sessionContext.getAllSessionParameters(),
            Collections.<String>emptySet(), Collections.<String>emptySet(), Collections.<RecordedResult>emptyList(),
            -1L, 0).withDecfloatVariables(sessionContext.getDecfloatVariableNames())
            .withVariablePrecisions(sessionContext.getVariablePrecisions()));
        StatementDraws.beginRecording();
        StatementResults.beginRecording();
        // What a failed statement of the same request read goes with it.
        queryExecutor.recordedReads().discard(StatementAnswers.endRecording());
        RecordedReads.forgetScans();
        StatementAnswers.beginRecording();
        runsLoggedApart.remove();
        statementLogged.remove();
        statementWorkStart.set(Long.valueOf(checkpointRule.threadWork()));
    }

    /**
     * Counts what the thread's outermost statement has worked since it was counted last, where the log holds it: a
     * replay does that work again.
     */
    private void countStatementWork() {
        final Long workStart = statementWorkStart.get();
        if (workStart != null && Boolean.TRUE.equals(statementLogged.get())) {
            final long now = checkpointRule.threadWork();
            checkpointRule.worked(now - workStart.longValue());
            statementWorkStart.set(Long.valueOf(now));
        }
    }

    /** Lets go of what {@link #beginWalStatement} noted, once the outermost statement is over. */
    private void endWalStatement() {
        countStatementWork();
        statementWorkStart.remove();
        statementLogged.remove();
        walStatementStart.remove();
        markUnloggedDraws(StatementDraws.endRecording(), false);
        StatementResults.endRecording(false);
        queryExecutor.recordedReads().discard(StatementAnswers.endRecording());
        runsLoggedApart.remove();
    }

    /**
     * A statement a block, a procedure or a procedure's handler ran committed work in a session of its own — EXECUTE
     * TASK, EXECUTE ALERT, ALTER PIPE … REFRESH — which no ROLLBACK of the transaction running it undoes. It is logged
     * at once, in a record of its own with what it drew, read and answered, placed where it ran; the statement that ran
     * it stays in its transaction and replays without running that work again.
     *
     * @param statementText the statement, as it ran
     * @param recorded      what it drew, read and answered
     * @return whether it was logged
     */
    private boolean logRunApart(final String statementText, final ApartRecording recorded) {
        if (Boolean.TRUE.equals(runsLogged.get()) && queryExecutor.runsTaskOrAlert(statementText)) {
            // The run has logged itself, and the statement did nothing besides.
            runsLogged.remove();
            return true;
        }
        if (wal == null || replaying || walStatementStart.get() == null || !isLoggableStatement(statementText)) {
            return false;
        }
        final WalStatementContext context = new WalStatementContext(
            lifetime + ":" + sessionContext.getSessionNumber(), sessionContext.getCurrentUser(),
            sessionContext.getCurrentRole(), new ArrayList<String>(sessionContext.getActiveRoles()),
            catalog.heldDatabaseName(), catalog.heldSchemaName(), null, recorded.getDraws(),
            sessionContext.getAllSessionVariables(), sessionContext.getAllSessionParameters(),
            Collections.<String>emptySet(), Collections.<String>emptySet(), recorded.getResults(),
            recorded.getAnswers(), false, walAppends.get(), 0)
            .withDecfloatVariables(sessionContext.getDecfloatVariableNames())
            .withVariablePrecisions(sessionContext.getVariablePrecisions());
        appendApplied(Collections.singletonList(statementText),
            Collections.singletonList(recorded.getStarted()), Collections.singletonList(context));
        runsLoggedApart.set(Boolean.TRUE);
        statementLogged.set(Boolean.TRUE);
        return true;
    }

    /**
     * A statement of a block or a procedure that runs its statements beside other sessions' requests is logged
     * where it ran, with what it drew, read and answered and the block's values written into its text: in its
     * transaction's record when one is open, which the commit appends, in a record of its own otherwise. The
     * statement that carries it is not logged (see {@link #recordStatementForWal}): a replay runs the records in
     * order, and could not run a CALL between the statements other sessions committed while it ran.
     *
     * @param statementText the statement, as it ran
     * @param recorded      what it drew, read and answered
     * @return whether it was logged
     */
    private boolean logScriptedStatement(final String statementText, final ApartRecording recorded) {
        if (wal == null || replaying || walStatementStart.get() == null || !isLoggableStatement(statementText)) {
            return false;
        }
        // A body that runs with its owner's rights creates what it creates as its owner.
        final String owner = sessionContext.getExecutableOwner();
        final WalStatementContext context = new WalStatementContext(
            lifetime + ":" + sessionContext.getSessionNumber(), sessionContext.getCurrentUser(),
            owner != null ? owner : sessionContext.getCurrentRole(),
            new ArrayList<String>(sessionContext.getActiveRoles()),
            catalog.heldDatabaseName(), catalog.heldSchemaName(), queryExecutor.getResultCache().getLastQueryId(),
            recorded.getDraws(), sessionContext.getAllSessionVariables(), sessionContext.getAllSessionParameters(),
            Collections.<String>emptySet(), Collections.<String>emptySet(), recorded.getResults(),
            answersInTask(recorded.getAnswers()), false, walAppends.get(), 0)
            .withDecfloatVariables(sessionContext.getDecfloatVariableNames())
            .withVariablePrecisions(sessionContext.getVariablePrecisions());
        if (transactionManager.hasActiveTransaction()) {
            transactionManager.getCurrentTransaction()
                .logStatementForWal(statementText, recorded.getStarted(), context);
            letReadsGoOnRollback(context);
        } else {
            appendApplied(Collections.singletonList(statementText),
                Collections.singletonList(recorded.getStarted()), Collections.singletonList(context));
        }
        statementLogged.set(Boolean.TRUE);
        return true;
    }

    /** What a statement's identities answered, with the task whose body it ran in, which a replay runs it inside of. */
    private static Map<String, List<String>> answersInTask(final Map<String, List<String>> answers) {
        final String task = TaskScheduler.currentTaskKey();
        if (task == null) {
            return answers;
        }
        final Map<String, List<String>> inTask = new LinkedHashMap<String, List<String>>(answers);
        inTask.put(IN_TASK, Collections.singletonList(task));
        inTask.put(IN_TASK_CONFIG, Collections.singletonList(TaskScheduler.currentGraphConfig()));
        return inTask;
    }

    private void recordStatementForWal(final String sql) {
        if (statementDepth.get().intValue() > 1) {
            // A statement a procedure's handler issues runs inside the CALL, whose replay runs the handler and
            // issues it again: logging it too applied it twice. Work it commits in a session of its own is logged
            // apart as it runs (see logRunApart); one that could not be stays with the CALL.
            return;
        }
        // A statement that ran a task, an alert or a pipe's load (EXECUTE TASK, EXECUTE ALERT, ALTER PIPE …
        // REFRESH) committed that work in a session of its own, so it is logged at once rather than inside the
        // caller's transaction: a ROLLBACK there leaves the work in place, and must leave its record too.
        final boolean ranOwnSession = queryExecutor.takeRanInOwnSession();
        final WalStatementContext started = statementDepth.get().intValue() == 1 ? walStatementStart.get() : null;
        // A request that ran its statements beside other sessions' requests logged each where it ran.
        // One that refreshed dynamic tables may have logged what each refresh published.
        final boolean logged = wal != null && !replaying && isLoggableStatement(sql) && !ScriptedRequest.active()
            && !Boolean.TRUE.equals(refreshLogged.get())
            && !(Boolean.TRUE.equals(runsLogged.get()) && queryExecutor.runsTaskOrAlert(sql));
        runsLogged.remove();
        if (logged) {
            statementLogged.set(Boolean.TRUE);
        }
        final List<CounterDraw> drawn =
            started != null ? StatementDraws.endRecording() : Collections.<CounterDraw>emptyList();
        // The rows the statement read by RESULT_SCAN go with its record, so the replay reads them again whatever its
        // own results are.
        final List<RecordedResult> read =
            started != null ? StatementResults.endRecording(logged) : Collections.<RecordedResult>emptyList();
        // So do the values its identities answered, which a replay in a session of its own answers again.
        final Map<String, List<String>> answered = started != null
            ? StatementAnswers.endRecording() : Collections.<String, List<String>>emptyMap();
        final boolean apart = Boolean.TRUE.equals(runsLoggedApart.get());
        runsLoggedApart.remove();
        markUnloggedDraws(drawn, logged);
        if (started != null) {
            walStatementStart.remove();
        }
        if (!logged) {
            queryExecutor.recordedReads().discard(answered);
            if (started != null) {
                keepUnloggedPoint();
            }
            return;
        }
        final List<String> statements = new ArrayList<String>();
        final List<Instant> instants = new ArrayList<Instant>();
        final List<WalStatementContext> contexts = new ArrayList<WalStatementContext>();
        statements.add(sql);
        instants.add(queryExecutor.currentStatementInstant());
        // The statement's own query ID goes with it, which a later statement may name as a time-travel point.
        contexts.add(started == null ? null : started.finished(queryExecutor.getResultCache().getLastQueryId(), drawn,
            read, answered, apart, walAppends.get()));
        if (transactionManager.hasActiveTransaction() && !ranOwnSession) {
            for (int i = 0; i < statements.size(); i++) {
                transactionManager.getCurrentTransaction()
                    .logStatementForWal(statements.get(i), instants.get(i), contexts.get(i));
                letReadsGoOnRollback(contexts.get(i));
            }
        } else {
            try {
                appendApplied(statements, instants, contexts);
            } catch (final RuntimeException notLogged) {
                // A checkpoint written now holds the statement's work as the log would have: it then stands.
                if (!transactionManager.isLastingTransaction()) {
                    checkpoint();
                }
                if (logBehind.get()) {
                    throw notLogged;
                }
            }
        }
    }

    /**
     * Appends the record of work that is already applied: a statement that ran in no transaction, or work committed in
     * a session of its own. A failed append leaves that work in place, where a failed commit's goes, so the engine is
     * behind its log until a checkpoint holds it (see {@link #logBehind}).
     */
    private void appendApplied(final List<String> statements, final List<Instant> instants,
                               final List<WalStatementContext> contexts) {
        synchronized (walAppends) {
            try {
                requireLogWhole();
                appendTransactionToWal(statements, instants, contexts);
            } catch (final IOException | RuntimeException notLogged) {
                fallBehind();
                throw new RuntimeException(notLogged.getMessage() + STANDS_UNLOGGED, notLogged);
            }
        }
    }

    /**
     * Refuses a statement while applied work is missing from the write-ahead log (see {@link #logBehind}), once a
     * checkpoint tried first could not be written: what it changed would rest on work a restart does not bring back,
     * and what it read could be that work. A ROLLBACK still runs, and so does a COMMIT, which rolls a transaction that
     * wrote back and says so: a session's open transaction ends, and lets the checkpoint in.
     */
    private void refuseWhileLogBehind(final String sql) {
        if (!logBehind.get() || wal == null || replaying || statementDepth.get().intValue() != 0
                || ParallelDmlRequest.endsTransaction(sql)) {
            return;
        }
        final long now = System.nanoTime();
        if (!transactionManager.isLastingTransaction() && (now - behindReadsTry >= 0L || isLoggableStatement(sql))) {
            checkpoint();
            // Each read would otherwise begin a checkpoint of all the data on a disk that has no room for one.
            behindReadsTry = System.nanoTime() + BEHIND_READS_WAIT * (System.nanoTime() - now);
        }
        if (logBehind.get()) {
            throw new RuntimeException(LOG_BEHIND_REFUSAL);
        }
    }


    /**
     * Whether this statement belongs in the write-ahead log. The answer comes from the parse tree —
     * see {@link WalStatementKinds}, which owns the rule — because the leading keyword does not
     * identify the family: {@code BEGIN} opens a transaction AND a procedural block, so reading the
     * text dropped the DML inside an anonymous {@code BEGIN … END} block and lost those rows on the
     * next restart.
     */
    private boolean isLoggableStatement(final String sql) {
        return queryExecutor.isDurableStatement(sql) || WalStatementKinds.writesDurably(sql);
    }

    /** The loggability decision, exposed so tests can assert it family by family. */
    public boolean isDurableStatementForTesting(final String sql) {
        return isLoggableStatement(sql);
    }

    /**
     * Write a WAL checkpoint: snapshot the full state durably, append a checkpoint marker (the atomic pivot —
     * recovery keys off the LAST marker, so a crash before it leaves an ignored orphan snapshot), then
     * truncate the log to the marker and drop superseded snapshots. No-op while a transaction is open, an
     * explicit one or the implicit one AUTOCOMMIT off keeps (its statements aren't committed yet). Safe to call
     * explicitly; also driven by {@code durability.checkpointInterval}.
     */
    public void checkpoint() {
        checkpoint(false);
    }

    /**
     * {@link #checkpoint()}, or where only a checkpoint that is due was asked for - one owed, or the interval's -
     * that checkpoint unless another thread has written it by the time this one holds the engine: several
     * statements that end at once and each find one due write it once between them.
     *
     * @param whileDue whether to write the checkpoint only while one is still due
     */
    private void checkpoint(final boolean whileDue) {
        if (wal == null) {
            return;
        }
        if (runsLent()) {
            // The thread this one runs a statement for holds the engine and waits for it: taking it here would wait
            // for good. The checkpoint stays owed, and the statement that thread runs writes it as it ends.
            checkpointOwed.set(true);
            return;
        }
        // Alone, as a request that writes runs: a commit appended between the snapshot's walk and the marker would
        // count as folded into a snapshot that never saw it. The wrapper's lock before the monitor, as everywhere.
        final ExclusiveEngineLock lock = exclusiveLock;
        final ExclusiveEngineLock held = enterExclusive();
        if (held == null && lock != null && !lock.keepsStill()) {
            // A request that shares the engine and reads without holding its data cannot keep another session's
            // statement from applying its changes meanwhile: the checkpoint stays owed, for the next statement that
            // holds the engine still to write as it ends.
            checkpointOwed.set(true);
            return;
        }
        try {
            synchronized (this) {
                if (!whileDue || checkpointOwed.get() || checkpointIntervalReached()) {
                    checkpointAlone();
                }
            }
        } finally {
            leaveExclusive(held);
        }
    }

    /**
     * Whether as many transactions were logged since the last checkpoint as the configured interval holds, or, where the
     * interval is the engine's to choose, the log has outgrown the last checkpoint (see {@link CheckpointRule}).
     */
    private boolean checkpointIntervalReached() {
        if (config.isWalCheckpointAuto()) {
            return wal != null && checkpointRule.due(wal.bytesSinceCheckpoint());
        }
        final int interval = config.getWalCheckpointInterval();
        return interval > 0 && txnsSinceCheckpoint.get() >= interval;
    }

    /**
     * Sets the lock a wrapper serves this engine's requests under (see {@link ConcurrentDatabaseEngine}): what the
     * engine runs on a thread of its own - a scheduled task run, an alert's evaluation, a dynamic table's refresh, a
     * checkpoint - takes it before the engine's monitor, so that it never runs beside a request. Without one such
     * work holds the monitor alone, as the in-process connections' statements and {@link #execute} do.
     *
     * @param lock the lock, or null for none
     */
    /**
     * Whether the calling thread holds the engine alone where other sessions' queries could share it (see
     * {@link ExclusiveEngineLock#keepsQueriesWaiting}): work that serves later readers and can as well be done by
     * one of them is left to them.
     *
     * @return true where the calling thread keeps the other sessions' queries waiting
     */
    public boolean keepsQueriesWaiting() {
        final ExclusiveEngineLock lock = exclusiveLock;
        return lock != null && lock.keepsQueriesWaiting();
    }

    public void setExclusiveLock(final ExclusiveEngineLock lock) {
        this.exclusiveLock = lock;
    }

    /**
     * Whether the calling thread runs a statement for one another thread runs and holds the engine for, waiting for
     * it meanwhile (see {@link #beginLentStatement}): it runs under that thread's hold, and takes nothing itself.
     */
    private boolean runsLent() {
        return lentDepth.get().intValue() > 0;
    }

    /**
     * Takes the wrapper's lock for the calling thread where one is set: the lock taken, or null. Where none is set
     * the caller's work runs on the monitor, and the thread holds from here what the locks are made holding (see
     * {@link #access}): they are made once the work has ended, not while the thread waits for the monitor, where it
     * would go on to run holding the monitor alone beside the requests that hold the locks. A thread on the monitor
     * already holds what the locks wait for.
     */
    private ExclusiveEngineLock enterExclusive() {
        ExclusiveEngineLock lock = exclusiveLock;
        if (lock == null) {
            if (Thread.holdsLock(this)) {
                return null;
            }
            monitorWork.lock();
            lock = exclusiveLock;
            if (lock == null) {
                return onMonitor;
            }
            // The locks were made meanwhile: the work runs under them.
            monitorWork.unlock();
        }
        return lock.acquire() ? lock : null;
    }

    /** Gives back what {@link #enterExclusive} took. */
    private static void leaveExclusive(final ExclusiveEngineLock held) {
        if (held != null) {
            held.release();
        }
    }

    /** {@link #checkpoint}'s work, holding the engine. */
    private void checkpointAlone() {
        checkpointAlone(false);
    }

    /**
     * {@link #checkpointAlone()}, or the one a shutdown writes.
     *
     * @param last whether nothing is logged after it: a transaction another session left open then ends uncommitted,
     *             and holds no checkpoint off
     */
    private void checkpointAlone(final boolean last) {
        if (transactionManager.isLastingTransaction() || !last && transactionManager.holdsLoggedStatements()) {
            // Another session's open transaction counts too: its statements replay after the checkpoint, over what
            // the snapshot holds of the commits made since they ran.
            logger.warn("Skipping WAL checkpoint while a transaction is open");
            return;
        }
        // Taken for this checkpoint, and owed again when it fails.
        final boolean owed = checkpointOwed.getAndSet(false);
        // The snapshot is written through file channels, which a thread whose interrupt flag is set cannot use.
        final boolean interrupted = InterruptHold.take();
        Path unfinished = null;
        boolean marked = false;
        try {
            checkpointSeq++;
            // A file a purge takes off its stage from now on may postdate the snapshot.
            purgedFileHold.setGeneration(checkpointSeq);
            final String ref = "cp-" + checkpointSeq;
            final Path dir = checkpointDir().resolve(ref);
            unfinished = dir;
            // The points kept beside the log so far go into the snapshot, which keeps every point the history has.
            final long pointsKept = pointLog == null ? 0L : pointLog.mark();
            // 1. durable snapshot, whose rows are only those no checkpoint before it wrote
            persistenceManager.writeCheckpoint(checkpoints(), ref, checkpointSeq, catalog, storageEngine);
            if (failedLogUnkept) {
                logger.warn("The write-ahead log holds transactions recovery could not re-apply; it is kept as it was"
                    + " in {}", wal.keepCopy());
                failedLogUnkept = false;
            }
            marked = true;
            wal.appendCheckpoint(ref);                                       // 2. marker + fsync = pivot
            unfinished = null;
            checkpoints().committed();
            wal.truncateToCheckpoint(ref);                                   // 3. bound the log
            if (pointLog != null) {
                pointLog.dropBefore(pointsKept);
            }
            deleteSupersededCheckpoints(ref);
            dropRowsNoCheckpointNames();
            // The snapshot holds what every refresh of a secondary database before it applied.
            replicaFiles().dropApplied();
            // So it does what every refresh of a dynamic table before it left.
            refreshFiles().dropLogged();
            // The snapshot holds the loads whose files a purge took before it.
            purgedFileHold.release(checkpointSeq);
            txnsSinceCheckpoint.set(0);
            checkpointRule.checkpointed(sizeOf(dir));
            logBehind.set(false);
            logger.info("WAL checkpoint {} written; log truncated", ref);
        } catch (final Exception e) {
            if (owed) {
                checkpointOwed.set(true);
            }
            logger.error("WAL checkpoint failed", e);
            checkpointRule.failed(wal.bytesSinceCheckpoint());
            if (unfinished != null && marked && wal.holdsFailed()) {
                // The marker that names it may stand in the log: a restart then starts from it.
                logger.warn("The checkpoint {} is kept: the log could not be corrected", unfinished);
                checkpoints().abandon(true);
            } else if (unfinished != null) {
                // No marker names it, and on a disk that filled up it holds what the log needs to grow.
                CheckpointFiles.deleteCheckpoint(unfinished);
                checkpoints().abandon(false);
            }
        } finally {
            if (statementWorkStart.get() != null) {
                // No replay writes the checkpoint again: its work is not the work of the statement that ended with it.
                statementWorkStart.set(Long.valueOf(checkpointRule.threadWork()));
            }
            InterruptHold.giveBack(interrupted);
        }
    }

    /** Auto-checkpoint once enough transactions have accumulated since the last checkpoint (off when the
     *  configured interval is 0). Called after each statement, outside any open explicit transaction. */
    private void maybeAutoCheckpoint() {
        if (wal == null || replaying) {
            return;
        }
        countStatementWork();
        // Held while any session's transaction has logged statements, and tried again after the next statement.
        if (checkpointIntervalReached() && !transactionManager.isLastingTransaction()
                && !transactionManager.holdsLoggedStatements()) {
            checkpoint(true);
        }
    }

    /**
     * Opens the points log beside the write-ahead log and anchors what it keeps, once the replay has run the logged
     * statements its places are mapped through: each point at the place the replay gave the last logged statement
     * visible by it, or at its own place when none was, which the checkpoint the replay began from keeps. The file is
     * rewritten with exactly those points, so a torn last entry a crash left goes.
     */
    private void openPointLog() {
        try {
            pointLog = new QueryPointLog(Path.of(config.getWalFile() + ".points"));
            final List<QueryPointSnapshot> points = pointLog.readAll();
            for (final QueryPointSnapshot point : points) {
                queryExecutor.getQueryHistoryTracker().anchor(point.queryId, point.toHistory(
                    placeThrough(point.startThrough, point.startSequence),
                    placeThrough(point.visibleThrough, point.visibleSequence)));
            }
            pointLog.rewrite(points);
        } catch (final IOException e) {
            logger.warn("Could not open the time-travel points beside the write-ahead log", e);
            pointLog = null;
        }
    }

    /**
     * The place a point keeps from a former engine reads at now: the place the replay gave the logged statement it is
     * mapped through, or the point's own place when it names none or that statement was not replayed.
     */
    private long placeThrough(final String through, final long place) {
        if (through == null) {
            return place;
        }
        final long refreshed = queryExecutor.getQueryHistoryTracker().loggedRefreshVisibleFrom(through);
        if (refreshed >= 0) {
            return refreshed;
        }
        final QueryHistory logged = queryExecutor.getQueryHistoryTracker().getQueryById(through);
        return logged != null && logged.getVisibleSequence() >= 0 ? logged.getVisibleSequence() : place;
    }

    /**
     * Keeps, in the points log, the time-travel point of a statement the write-ahead log holds no record of — a query,
     * a SHOW — so a point naming its query ID reads where it did after a restart: each of its places mapped through the
     * last logged statement visible by it, which a restart's replay places anew. A statement inside an open
     * transaction has no visible place yet and is not kept.
     */
    private void keepUnloggedPoint() {
        if (pointLog == null) {
            return;
        }
        final String queryId = queryExecutor.getResultCache().getLastQueryId();
        final QueryHistory statement = queryId == null ? null
            : queryExecutor.getQueryHistoryTracker().getQueryById(queryId);
        if (statement == null || !queryId.equals(statement.getQueryId()) || statement.getVisibleSequence() < 0) {
            return;
        }
        final QueryPointSnapshot point = QueryPointSnapshot.of(queryId, statement);
        point.startThrough = loggedAs(queryExecutor.getQueryHistoryTracker()
            .lastLoggedVisibleBy(statement.getStartSequence()));
        point.visibleThrough = loggedAs(queryExecutor.getQueryHistoryTracker()
            .lastLoggedVisibleBy(statement.getVisibleSequence()));
        try {
            pointLog.append(point);
        } catch (final IOException e) {
            logger.warn("Could not keep a statement's time-travel point beside the write-ahead log", e);
        }
    }

    /** The query ID the log holds a statement under, or null for none. */
    private static String loggedAs(final QueryHistory statement) {
        return statement == null ? null : statement.getLoggedAs();
    }

    /** The checkpoints beside the log, which know the rows the last one wrote. */
    private CheckpointStore checkpoints() {
        if (checkpointStore == null) {
            checkpointStore = persistenceManager.checkpoints(checkpointDir());
        }
        return checkpointStore;
    }

    /**
     * Deletes the files of rows the last checkpoint does not name. While one recovery could not read is kept, or the
     * log may name one that failed, what those name is not told, and every file stays.
     */
    private void dropRowsNoCheckpointNames() {
        if (unreadableCheckpoints.isEmpty() && !wal.holdsFailed()) {
            checkpoints().dropUnnamed();
        }
    }

    /** Directory holding checkpoint snapshots, beside the WAL file. */
    private Path checkpointDir() {
        return walDataDir().resolve("wal-checkpoints");
    }

    /** The directory the WAL file is in. */
    private Path walDataDir() {
        final Path parent = Path.of(config.getWalFile()).getParent();
        return (parent != null) ? parent : Path.of(".");
    }

    /** Highest existing {@code cp-<n>} sequence under the checkpoint directory, so a fresh run names new
     *  checkpoints without colliding with snapshots left by a prior run. */
    private long scanMaxCheckpointSeq() {
        final Path dir = checkpointDir();
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        long max = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "cp-*")) {
            for (final Path p : stream) {
                final String name = p.getFileName().toString();
                try {
                    final long n = Long.parseLong(name.substring("cp-".length()));
                    if (n > max) {
                        max = n;
                    }
                } catch (final NumberFormatException ignored) {
                    // not a cp-<n> directory — skip
                }
            }
        } catch (final IOException e) {
            logger.warn("Could not scan WAL checkpoint directory {}", dir, e);
        }
        return max;
    }

    /**
     * Deletes the snapshots a former run began and did not end - it was killed meanwhile - which nothing reads: a
     * snapshot's state is written last, so one without it was never whole. So it does the rows such a one wrote.
     */
    private void dropUnfinishedCheckpoints() {
        final Path dir = checkpointDir();
        if (!Files.isDirectory(dir)) {
            return;
        }
        boolean others = false;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "cp-*")) {
            for (final Path p : stream) {
                others |= CheckpointFiles.isWhole(p) && !p.getFileName().toString().equals(recoveredCheckpoint);
                if (Files.isDirectory(p) && !CheckpointFiles.isWhole(p)
                        && !unreadableCheckpoints.contains(p.getFileName().toString())) {
                    CheckpointFiles.deleteCheckpoint(p);
                }
            }
        } catch (final IOException e) {
            logger.warn("Could not clean up unfinished WAL checkpoints in {}", dir, e);
            others = true;
        }
        if (!others) {
            dropRowsNoCheckpointNames();
        }
    }

    /** The bytes of the files beside the log that hold the refreshes its records name. */
    private long besideLogBytes() {
        return sizeOf(walDataDir().resolve("wal-refreshes")) + sizeOf(walDataDir().resolve("wal-replicas"));
    }

    /** The bytes of the files under a directory; what cannot be read counts for nothing. */
    private static long sizeOf(final Path directory) {
        if (!Files.isDirectory(directory)) {
            return 0L;
        }
        long bytes = 0L;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (final Path entry : entries) {
                bytes += Files.isDirectory(entry) ? sizeOf(entry) : Files.size(entry);
            }
        } catch (final IOException unreadable) {
            logger.debug("Could not size {}", directory, unreadable);
        }
        return bytes;
    }

    private void deleteSupersededCheckpoints(final String keepRef) {
        final Path dir = checkpointDir();
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "cp-*")) {
            for (final Path p : stream) {
                final String ref = p.getFileName().toString();
                if (!ref.equals(keepRef) && !unreadableCheckpoints.contains(ref)) {
                    CheckpointFiles.deleteCheckpoint(p);
                }
            }
        } catch (final IOException e) {
            logger.warn("Could not clean up superseded WAL checkpoints in {}", dir, e);
        }
    }

    private void initializeSystemObjects() {
        // Create the default user from config and set it as the current session user
        // Create the default user and set it as the current session user.
        // Security enforcement continues to use the SYSTEM bypass for existing behaviour;
        // the default user is visible via CURRENT_USER() and in query history.
        final String defaultUser = config.getDefaultUser();
        try {
            catalog.getUser(defaultUser);
        } catch (final RuntimeException e) {
            catalog.createUser(defaultUser);
        }
        catalog.grantRoleToUserBySystem("ORGADMIN", defaultUser);
        catalog.grantRoleToUserBySystem("ACCOUNTADMIN", defaultUser);
        sessionContext.setDisplayUser(defaultUser);
    }

    /**
     * Point the fresh session at the configured default database/schema ({@code database.default}
     * / {@code schema.default}), creating them on first boot. Unset, the session has no current
     * database, as a session of an account whose user has no default namespace.
     */
    private void applyConfiguredDefaults() {
        if (config.getDefaultDatabase() == null) {
            return;
        }
        final String defaultDatabase = config.getDefaultDatabase().toUpperCase(Locale.ROOT);
        final String defaultSchema = config.getDefaultSchema().toUpperCase(Locale.ROOT);
        // Created at the engine's first start, as the built-in objects are: a restart that makes them again from no
        // checkpoint reports the creation they had.
        final Instant firstStart = wal != null ? wal.firstStart() : started;
        try {
            catalog.getDatabase(defaultDatabase);
        } catch (final RuntimeException e) {
            catalog.createDatabase(defaultDatabase);
            BuiltInObjects.stamp(catalog.getDatabase(defaultDatabase), firstStart);
        }
        catalog.useDatabase(defaultDatabase);
        final Database database = catalog.getDatabase(defaultDatabase);
        try {
            database.getSchema(defaultSchema);
        } catch (final RuntimeException e) {
            final Schema schema = new Schema(defaultSchema);
            schema.restoreCreatedTime(firstStart);
            database.addSchema(schema);
        }
        catalog.useSchema(defaultSchema);
    }

    private void initializePersistence() {
        if (!config.isPersistenceEnabled()) {
            return;
        }
        if (config.isWalEnabled()) {
            // Snapshot persistence and WAL recovery cannot both restore at startup: loadCatalog would
            // restore the newest autosave and the WAL replay would then re-apply every transaction since
            // the last WAL checkpoint on top of it (double-apply). With the WAL on, its checkpoint+replay
            // is the authoritative restore path, so snapshot persistence is ignored entirely.
            logger.warn("persistence.enabled is ignored while durability.walEnabled=true — "
                + "WAL recovery (checkpoint + replay) is the authoritative restore path");
            return;
        }

        try {
            persistenceManager.initialize();
            persistenceManager.loadCatalog(catalog, storageEngine);
            persistenceManager.startAutoSave(catalog, storageEngine, new AutoSaveGuard() {
                @Override
                public void runAlone(final Runnable save) {
                    // As a checkpoint: the wrapper's lock before the monitor, so no statement runs beside the save.
                    final ExclusiveEngineLock held = enterExclusive();
                    try {
                        synchronized (DatabaseEngine.this) {
                            save.run();
                        }
                    } finally {
                        leaveExclusive(held);
                    }
                }
            });
            logger.info("Persistence loaded from: {}", config.getPersistenceDirectory());
        } catch (final Exception e) {
            logger.error("Failed to initialize persistence", e);
            throw new RuntimeException("Failed to initialize persistence", e);
        }
    }

    /**
     * Execute a SQL statement or script.
     *
     * <p>Without a wrapper's lock (see {@link #setExclusiveLock}) the statement holds the engine's monitor while it
     * runs, so that statements callers send from several threads, and what the engine runs on a thread of its own -
     * a scheduled task run, an alert's evaluation, a dynamic table's refresh, a checkpoint - run one at a time
     * rather than beside each other. Under the locks in-process connections share (see {@link #access}) it takes the
     * engine alone instead; under a wrapper's own lock the wrapper decides what runs at once.
     */
    public ExecutionResult execute(final String sql) {
        if (runsLent()) {
            return executeStatement(sql);
        }
        ExclusiveEngineLock lock = exclusiveLock;
        if (lock == null) {
            synchronized (this) {
                // Read again on the monitor: a client that asked for the engine's locks meanwhile (see #access)
                // waited for the statements on the monitor, and every statement after them runs under the locks.
                lock = exclusiveLock;
                if (lock == null) {
                    return executeStatement(sql);
                }
            }
        }
        if (!lock.guardsCallers()) {
            return executeStatement(sql);
        }
        // Beside in-process clients: a caller that holds nothing of the lock takes it alone, and one inside a
        // request of its own thread runs on under what that request holds.
        final ExclusiveEngineLock held = lock.acquire() ? lock : null;
        try {
            return executeStatement(sql);
        } finally {
            leaveExclusive(held);
        }
    }

    /**
     * The locks the engine's in-process clients and a wrapper that shares it serve their requests under, made the
     * first time one of them asks: from then on a statement sent to the engine itself runs alone under them rather
     * than on the engine's monitor.
     *
     * @return the engine's locks
     */
    public EngineAccess access() {
        EngineAccess held = access;
        if (held == null) {
            // On the engine's monitor: the statements that still run on it end first, so none of them runs beside
            // the first statement that runs under the locks. And after the work the engine does on threads of its
            // own that found no lock (see #enterExclusive); a thread on the monitor cannot wait for that work, which
            // waits for the monitor.
            final boolean afterOwnWork = !Thread.holdsLock(this);
            if (afterOwnWork) {
                monitorWork.lock();
            }
            try {
                synchronized (this) {
                    synchronized (accessMaking) {
                        held = access;
                        if (held == null) {
                            held = new EngineAccess(this, true);
                            access = held;
                        }
                    }
                }
            } finally {
                if (afterOwnWork) {
                    monitorWork.unlock();
                }
            }
        }
        return held;
    }

    /**
     * The engine's locks where a client has asked for them (see {@link #access}).
     *
     * @return the locks, or null while statements still run on the engine's monitor
     */
    public EngineAccess accessIfMade() {
        return access;
    }

    /** The locks of a wrapper that made this engine for itself: its requests alone reach the engine. */
    EngineAccess ownAccess() {
        // After what the engine does on threads of its own that found no lock, as #access makes them: a save or a
        // run a restored engine has started by now ends on the monitor first.
        monitorWork.lock();
        try {
            synchronized (this) {
                synchronized (accessMaking) {
                    if (access == null) {
                        access = new EngineAccess(this, false);
                    }
                    return access;
                }
            }
        } finally {
            monitorWork.unlock();
        }
    }

    /**
     * What the calling thread has bound of the session whose statement it runs, for a thread it lends statements
     * to (see {@link #beginLentStatement(LentScope)}). Taken again after each statement the lender runs, it follows
     * a USE or a BEGIN.
     *
     * @return the scope; empty on an engine used with no session
     */
    public LentScope lendableScope() {
        return new LentScope(catalog.currentSessionScope(), transactionManager.isAutoCommit(),
            getQueryResultCache().boundSessionScope(), securityManager.getSessionContext().getBoundSettings(),
            transactionManager.getCurrentTransactionId(), TableLockGate.meetsLocks(), HandlerCall.current());
    }

    /**
     * The statements the calling thread sends until {@link #endLentStatement} run on behalf of a statement another
     * thread runs, and holds the engine for, while it waits for them: a stored procedure's handler that hands its
     * session to a worker thread and waits for the worker's query. They run under what that statement holds rather
     * than wait for it, which would wait for good, and in the lender's session: the calling thread reads names
     * where that session stands, sees its temporary objects and variables, and runs in its transaction.
     *
     * <p>Nothing but a handler's run that is under way lends (see {@link HandlerCall}): the engine enters the run
     * the scope names here and leaves it in {@link #endLentStatement}, so the lender's statement does not go on
     * beside a lent one, and a thread whose scope names no run, or one that has ended, is refused instead of
     * running with nothing held.
     *
     * @param scope what the lender had bound, from {@link #lendableScope}
     * @throws IllegalStateException when the scope was taken outside a handler's run
     * @throws UnsupportedOperationException when the handler has returned
     */
    public void beginLentStatement(final LentScope scope) {
        final int depth = lentDepth.get().intValue();
        if (depth == 0) {
            final HandlerCall lender = scope == null ? null : scope.lender();
            if (lender == null) {
                throw new IllegalStateException("A statement runs under what another thread's statement holds only"
                    + " while a stored procedure's handler runs on that thread");
            }
            lender.enterLent();
            lentInto.set(lender);
        }
        lentDepth.set(Integer.valueOf(depth + 1));
        if (depth != 0) {
            return;
        }
        try {
            if (scope.waitsForLocks()) {
                TableLockGate.refuseHeld(true);
            }
            if (scope.ofSession()) {
                lentBound.set(Boolean.TRUE);
                catalog.restoreSessionScope(scope.catalogScope());
                transactionManager.beginSessionAutoCommit(scope.autoCommit());
                getQueryResultCache().beginSessionScope(scope.historySession());
                securityManager.getSessionContext().bindSettings(scope.settings());
                transactionManager.setCurrentTransaction(scope.transactionId());
            }
        } catch (final RuntimeException | Error notBound) {
            // Nothing was begun: the run is left again, or its end would wait for this statement for good.
            endLentStatement();
            throw notBound;
        }
    }

    /** Ends what {@link #beginLentStatement} began. */
    public void endLentStatement() {
        final int depth = lentDepth.get().intValue() - 1;
        lentDepth.set(Integer.valueOf(depth));
        if (depth != 0) {
            return;
        }
        try {
            TableLockGate.refuseHeld(false);
            if (lentBound.get() != null) {
                lentBound.remove();
                catalog.clearSessionScope();
                transactionManager.clearSessionAutoCommit();
                getQueryResultCache().clearSessionScope();
                securityManager.getSessionContext().unbindSettings();
                transactionManager.setCurrentTransaction(null);
            }
        } finally {
            // Last: the lender's thread goes on in the engine once its run holds no lent statement.
            final HandlerCall lender = lentInto.get();
            lentInto.remove();
            if (lender != null) {
                lender.leaveLent();
            }
        }
    }

    /** {@link #execute}'s work, under what serializes it. */
    private ExecutionResult executeStatement(final String sql) {
        // A statement a handler issues from inside a procedure arrives here too: one issued past the depth bodies
        // run to ends its body (see CallDepth). A statement the session sends runs in no body.
        CallDepth.requireMayIssue(transactionManager.scopeDepth());
        if (stopped) {
            throw new IllegalStateException(SHUT_DOWN_REFUSAL);
        }
        refuseWhileLogBehind(sql);
        sessionContext.setCurrentStatement(sql);
        if (logger.isDebugEnabled()) {
            logger.debug("Executing SQL: {}", SecretLiteralMask.of(sql));
        }

        // Bind this session's JSON_INDENT for the statement's duration. Reading it per statement,
        // rather than pushing it from ALTER SESSION, keeps a width one session set from surviving
        // into whatever runs on this thread next.
        bindJsonIndent();

        // Snowflake: a failed statement inside an explicit transaction rolls back ITSELF but leaves the
        // transaction open. The savepoint marks where the statement starts in the write set, and in the
        // transaction's log where DML applies at once, so exactly this statement's changes are undone on failure.
        final WriteSetSavepoint stmtSavepoint =
            transactionManager.isLastingTransaction()
                ? transactionManager.getCurrentTransaction().beginStatementSavepoint() : null;

        // A request of several statements commits, logs and rolls back statement by statement, as the
        // account does; the flag records that its boundaries were reported, so the request as a whole is
        // neither logged again nor rolled back again below.
        final boolean[] statementByStatement = {false};
        final WriteSetSavepoint[] statementSavepoint = {null};
        // Set when a stage of a ->> chain failed and undid itself: the statement's own undo then leaves be.
        final boolean[] stageUndone = {false};
        // Set while a statement of such a request runs: an Error escapes past its failure's report.
        final boolean[] statementOpen = {false};
        statementDepth.set(Integer.valueOf(statementDepth.get().intValue() + 1));
        if (statementDepth.get().intValue() == 1) {
            // A debt an earlier statement on this thread left unsettled is not this one's.
            CheckpointDebt.settle();
            CheckpointDebt.settleUnlogged();
            CheckpointDebt.takeRebound();
            outermostStatement.set(sql);
        }
        final EngineConfig displacedEngine = RunningEngine.enter(config);
        final Boolean displacedConversions = VariantJsonFormat.beginConversions();
        final StatementBoundaries boundaries = new StatementBoundaries() {
            @Override
            public void begin() {
                statementByStatement[0] = true;
                statementOpen[0] = true;
                queryExecutor.takeRanInOwnSession();
                beginWalStatement();
                statementSavepoint[0] = transactionManager.isLastingTransaction()
                    ? transactionManager.getCurrentTransaction().beginStatementSavepoint() : null;
            }

            @Override
            public void complete(final String statementText) {
                recordStatementForWal(statementText);
                transactionManager.autocommitStatementEnd();
                if (statementSavepoint[0] != null && transactionManager.isLastingTransaction()) {
                    transactionManager.getCurrentTransaction().getWriteSet()
                        .endStatementSavepoint(statementSavepoint[0]);
                }
                statementSavepoint[0] = null;
                statementOpen[0] = false;
            }

            @Override
            public void fail(final RuntimeException cause) {
                markUnloggedDraws(StatementDraws.endRecording(), false);
                if (stageUndone[0]) {
                    releaseRequestSavepoint(statementSavepoint[0]);
                } else {
                    rollbackFailedStatement(statementSavepoint[0], cause);
                }
                stageUndone[0] = false;
                statementSavepoint[0] = null;
                statementOpen[0] = false;
            }

            @Override
            public WriteSetSavepoint beginStage() {
                return transactionManager.isLastingTransaction()
                    ? transactionManager.getCurrentTransaction().beginStatementSavepoint() : null;
            }

            @Override
            public void completeStage(final WriteSetSavepoint savepoint, final boolean commit) {
                if (savepoint != null && transactionManager.isLastingTransaction()) {
                    transactionManager.getCurrentTransaction().getWriteSet().endStatementSavepoint(savepoint);
                }
                if (commit) {
                    transactionManager.autocommitStatementEnd();
                }
            }

            @Override
            public void failStage(final WriteSetSavepoint savepoint, final RuntimeException cause) {
                // Without a savepoint the stage's transaction holds its work alone: the ones before it committed, or
                // it opened the transaction AUTOCOMMIT off holds.
                rollbackFailedStatement(savepoint, cause);
                stageUndone[0] = true;
                statementByStatement[0] = true;
            }
        };
        final StatementBoundaries displacedBoundaries = queryExecutor.bindStatementBoundaries(boundaries);

        try {
            // Parse and execute the SQL. Dirty-mark BEFORE executing: an attempt is enough (see
            // noteStatementExecuted), and marking after a success would miss failure side effects.
            persistenceManager.noteStatementExecuted();
            // What an earlier statement on this thread ran in a session of its own is no concern of this one's.
            queryExecutor.takeRanInOwnSession();
            beginWalStatement();
            final List<ResultSet> results = queryExecutor.execute(sql);

            // A statement that shared the engine while it computed holds it alone by now (see OptimisticWrite): one
            // that still shares it wrote nothing through the DML dispatch, and takes it alone for what follows.
            OptimisticWrite.takeExclusive();
            // Marked again now that no checkpoint runs beside it: one may have run since the statement began.
            persistenceManager.noteStatementExecuted();

            // Record this statement for the WAL before the autocommit commit, so the commit logs it as part
            // of its transaction; an explicit BEGIN…COMMIT buffers each statement until COMMIT.
            if (!statementByStatement[0]) {
                recordStatementForWal(sql);
            }

            // Autocommit commits at statement end — UNLESS an explicit BEGIN is in effect, which suspends
            // autocommit until COMMIT/ROLLBACK (Snowflake semantics).
            transactionManager.autocommitStatementEnd();

            // Bound the WAL by checkpointing once enough transactions accumulate (no-op unless configured).
            maybeAutoCheckpoint();

            // Get the query ID from the result cache
            final String queryId = queryExecutor.getResultCache().getLastQueryId();

            if (stmtSavepoint != null && transactionManager.isLastingTransaction()) {
                transactionManager.getCurrentTransaction().getWriteSet().endStatementSavepoint(stmtSavepoint);
            }

            // The caller's rows are its own: a SELECT that reads a table's columns as they are would otherwise hand
            // out the stored rows themselves, and a change to one would rewrite the table and its history.
            final List<ResultSet> detached = new ArrayList<>(results.size());
            for (final ResultSet result : results) {
                detached.add(result == null ? null : result.detachedCopy());
            }
            return new ExecutionResult(true, detached, null, queryId);

        } catch (final SqlSyntaxException e) {
            OptimisticWrite.takeAll();
            ScriptedRequest.failed();
            // Log syntax errors with the failed query
            logger.error("SQL syntax error in query: {}\nError details:\n{}", LoggedStatementText.brief(sql),
                e.getMessage());
            if (!statementByStatement[0]) {
                rollbackFailedStatement(stmtSavepoint, e);
            } else {
                releaseRequestSavepoint(stmtSavepoint);
            }
            // Re-throw exception so tests and callers can handle it
            if (statementDepth.get().intValue() == 1) {
                throw StatementFailureSize.kept(e);
            }
            throw e;
        } catch (final Exception e) {
            // A failure is undone by a statement that holds the engine alone.
            OptimisticWrite.takeAll();
            ScriptedRequest.failed();
            if (queryExecutor.isUnrecorded()) {
                // The engine's own statement, whose refusal is its caller's to answer.
                logger.debug("Refused: {}\nError: {}", LoggedStatementText.brief(sql), e.getMessage());
            } else {
                logger.error("Error executing SQL: {}\nError: {}", LoggedStatementText.brief(sql), e.getMessage(), e);
            }
            if (!statementByStatement[0]) {
                rollbackFailedStatement(stmtSavepoint, e);
            } else {
                releaseRequestSavepoint(stmtSavepoint);
            }
            oweCheckpointForFailedStatements(sql);
            // Re-throw exception so tests can catch it; the client's statement reports at most what the account
            // sends back.
            if (statementDepth.get().intValue() == 1 && e instanceof RuntimeException) {
                throw StatementFailureSize.kept((RuntimeException) e);
            }
            throw e;
        } catch (final StackOverflowError overflow) {
            // Nesting the stack could not hold is the statement's failure like any other, undone and reported as
            // one, where it escaped as an Error past both.
            final RuntimeException failure = new RuntimeException(StatementNesting.REFUSAL);
            logger.error("Error executing SQL: {}\nError: {}", LoggedStatementText.brief(sql), failure.getMessage());
            undoAfterError(failure, stmtSavepoint, statementByStatement[0], statementOpen[0] ? boundaries : null);
            oweCheckpointForFailedStatements(sql);
            throw failure;
        } catch (final OutOfMemoryError exhausted) {
            // What the statement built is let go as its frames are left, so the heap is the other sessions' again:
            // the statement that ran it out is the one that fails, undone like any other.
            final RuntimeException failure = new RuntimeException("SQL execution error: the statement ran out of"
                + " memory. Set " + EngineConfig.PROP_QUERY_MEMORY_LIMIT_MB + " to refuse such a statement before"
                + " the heap is full.");
            logger.error("Error executing SQL: {}\nError: {}", LoggedStatementText.brief(sql), failure.getMessage());
            undoAfterError(failure, stmtSavepoint, statementByStatement[0], statementOpen[0] ? boundaries : null);
            oweCheckpointForFailedStatements(sql);
            throw failure;
        } catch (final Error escaped) {
            // Anything else that is no exception - a class a handler reaches that cannot be initialized or linked -
            // is undone as a failure is, or the transaction the statement began would hold its locks for no session.
            logger.error("Error executing SQL: {}\nError: {}", LoggedStatementText.brief(sql), escaped.toString());
            undoAfterError(new RuntimeException("SQL execution error: " + escaped, escaped), stmtSavepoint,
                statementByStatement[0], statementOpen[0] ? boundaries : null);
            oweCheckpointForFailedStatements(sql);
            throw escaped;
        } finally {
            RunningEngine.leave(displacedEngine);
            VariantJsonFormat.endConversions(displacedConversions);
            queryExecutor.restoreStatementBoundaries(displacedBoundaries);
            statementDepth.set(Integer.valueOf(statementDepth.get().intValue() - 1));
            if (statementDepth.get().intValue() == 0) {
                outermostStatement.remove();
                // Where DML applies at once, the versions of a statement no DML kind was noted for (see
                // StreamManager#noteImmediateStatement) are written as it ends.
                streamManager.endImmediateStatement(storageEngine, lastingTransaction());
                endWalStatement();
                oweCheckpointForUnreplayableReads(sql);
                checkpointAfterRun();
                UdfRuntimes.statementEnded();
                queryExecutor.releaseThreadCaches();
                HeapGuard.letGo();
            }
        }
    }

    /**
     * Undoes what a statement did that an Error ended, as a failure is undone: holding the engine, the statement of
     * a request of several that was running undone as its own failure, which the Error escaped past.
     *
     * @param failure              the failure the Error is
     * @param stmtSavepoint        the request's savepoint, or null
     * @param statementByStatement whether the request's statements end and fail each for itself
     * @param open                 the boundaries of the request whose statement was running, or null for none
     */
    private void undoAfterError(final RuntimeException failure, final WriteSetSavepoint stmtSavepoint,
                                final boolean statementByStatement, final StatementBoundaries open) {
        OptimisticWrite.takeAll();
        ScriptedRequest.failed();
        if (!statementByStatement) {
            rollbackFailedStatement(stmtSavepoint, failure);
            return;
        }
        if (open != null) {
            open.fail(failure);
        }
        releaseRequestSavepoint(stmtSavepoint);
    }

    /**
     * An outermost CALL, block or EXECUTE IMMEDIATE that failed may leave work its statements committed, or kept in
     * the session's transaction, which no log record carries: the statement is logged only when it succeeds, and the
     * statements it ran never are. Such a failure owes a checkpoint, as a task's run does (see {@link
     * #checkpointAfterRun}), which keeps that work, the sequence values it drew included, across a restart.
     */
    private void oweCheckpointForFailedStatements(final String sql) {
        if (wal == null || replaying || statementDepth.get().intValue() != 1
                || !queryExecutor.runsStatementsOfItsOwn(sql)) {
            return;
        }
        oweAtStatementEnd();
    }

    /**
     * A logged statement that read what its record cannot read again — a stage's files, a handler function's answers
     * (see {@link CheckpointDebt}) — owes a checkpoint, as a task's run does: a restart then starts after it and does
     * not run it a second time over files a purge or an overwrite changed, or a handler that answers otherwise. A
     * statement that changed what no record carries — a view stream its read re-bound — owes one whether the log keeps
     * it or not, and whether it succeeded or failed.
     */
    private void oweCheckpointForUnreplayableReads(final String sql) {
        logRebinds();
        final boolean unlogged = CheckpointDebt.settleUnlogged();
        // A refresh logged as what it published is not run again, whatever its query read.
        final boolean replaysStatement = !Boolean.TRUE.equals(refreshLogged.get());
        // Of a request whose statements are logged where they ran, each that read such a thing owes for itself.
        if (CheckpointDebt.settle() && replaysStatement && !ScriptedRequest.active() && wal != null && !replaying && isLoggableStatement(sql)
                || unlogged && wal != null && !replaying) {
            oweAtStatementEnd();
        }
    }

    /**
     * Gives the log the re-binds the thread's statement made of view streams, whichever transaction it ran in: a
     * re-bind stands though that rolls back. The checkpoint such a statement owes waits for every transaction open now,
     * and a process that ends before it would come back with the stream bound as it was, without the changes captured
     * since. Each is a record of its own that asks SYSTEM$STREAM_HAS_DATA, which re-binds the stream again on replay
     * and changes nothing else.
     */
    private void logRebinds() {
        final List<String> rebound = CheckpointDebt.takeRebound();
        if (wal == null || replaying) {
            return;
        }
        for (final String stream : rebound) {
            try {
                synchronized (walAppends) {
                    requireLogWhole();
                    appendTransactionToWal(Collections.singletonList("SELECT SYSTEM$STREAM_HAS_DATA("
                        + SqlStringLiterals.encode(stream) + ")"), Collections.singletonList(StatementClock.instant()),
                        Collections.<WalStatementContext>singletonList(null));
                }
            } catch (final IOException | RuntimeException notLogged) {
                // The checkpoint the statement owes keeps the re-bind all the same.
                logger.error("The re-bind of stream {} could not be logged", stream, notLogged);
            }
        }
    }

    /**
     * Lets go of the savepoint of a request whose statements each ended or undid themselves: the statement that
     * failed rolled itself back, and the ones before it stand.
     */
    private void releaseRequestSavepoint(final WriteSetSavepoint stmtSavepoint) {
        if (stmtSavepoint != null && stmtSavepoint.isSuperseded() && transactionManager.isLastingTransaction()) {
            transactionManager.getCurrentTransaction().rollbackToSavepoint(stmtSavepoint);
        }
    }

    /**
     * Undo a failed statement. Snowflake keeps an explicit transaction OPEN after a statement error,
     * rolling back only that statement — in deferred-apply mode, restore the write-set savepoint taken
     * before the statement. Otherwise (implicit/autocommit txn, or legacy immediate-apply) roll back the
     * whole transaction, which for an autocommit statement is exactly that one statement.
     */
    private void rollbackFailedStatement(final WriteSetSavepoint stmtSavepoint, final Exception cause) {
        try {
            undoFailedStatement(stmtSavepoint, cause);
        } finally {
            if (statementDepth.get().intValue() == 1) {
                // Where DML applies at once the undo leaves the statement's tables due a time-travel snapshot: it is
                // settled here, under what the statement holds, as a statement that ends well settles its own,
                // rather than left on the thread for whichever statement it runs next.
                try {
                    queryExecutor.snapshotWrittenTables();
                } catch (final RuntimeException notSettled) {
                    logger.error("Error settling the snapshots of a failed statement's tables", notSettled);
                }
            }
        }
    }

    /** {@link #rollbackFailedStatement}'s undo. */
    private void undoFailedStatement(final WriteSetSavepoint stmtSavepoint, final Exception cause) {
        if (stmtSavepoint != null && transactionManager.isLastingTransaction()) {
            transactionManager.getCurrentTransaction().rollbackToSavepoint(stmtSavepoint);
        } else if (transactionManager.isLastingTransaction()
                && transactionManager.getCurrentTransaction().isLeftByFailure()) {
            // The statement began the session's transaction and undid itself in it (see restartEmpty).
            transactionManager.getCurrentTransaction().endFailure();
        } else if (transactionManager.hasActiveTransaction()) {
            try {
                // A statement refused while it compiled never ran, so it ran in no transaction: LAST_TRANSACTION
                // answers what it answered before, where a statement that failed over a value leaves its own
                // rolled-back transaction there (live-verified).
                if (cause instanceof SqlSyntaxException
                        || cause != null && SqlCompilationError.isCompilationError(cause.getMessage())) {
                    transactionManager.rollbackUnrecorded();
                    return;
                }
                transactionManager.rollback();
            } catch (final Exception rollbackEx) {
                logger.error("Error rolling back transaction", rollbackEx);
            }
        }
    }

    /**
     * Execute a query and return a single result set
     */
    public ResultSet executeQuery(final String sql) {
        sessionContext.setCurrentStatement(sql);
        final ExecutionResult result = execute(sql);
        if (!result.isSuccess()) {
            throw new RuntimeException("Query execution failed: " + result.getErrorMessage());
        }
        if (result.getResultSets().isEmpty()) {
            return new ResultSet(new ArrayList<>());
        }
        return result.getResultSets().get(0);
    }

    /**
     * Execute an update statement (INSERT, UPDATE, DELETE)
     */
    public int executeUpdate(final String sql) {
        final ExecutionResult result = execute(sql);
        if (!result.isSuccess()) {
            throw new RuntimeException("Update execution failed: " + result.getErrorMessage());
        }
        return (int) result.getRowsAffected();
    }

    // Transaction Control
    public void beginTransaction() {
        transactionManager.beginTransaction();
    }

    public void commit() {
        transactionManager.commit();
    }

    public void rollback() {
        transactionManager.rollback();
    }

    public void setSavepoint(final String name) {
        transactionManager.setSavepoint(name);
    }

    public void rollbackToSavepoint(final String name) {
        transactionManager.rollbackToSavepoint(name);
    }

    public void releaseSavepoint(final String name) {
        transactionManager.releaseSavepoint(name);
    }

    public void setAutoCommit(final boolean autoCommit) {
        transactionManager.setAutoCommit(autoCommit);
    }

    public boolean isAutoCommit() {
        return transactionManager.isAutoCommit();
    }

    // Database Operations
    public void useDatabase(final String database) {
        catalog.useDatabase(database);
    }

    public void useSchema(final String schema) {
        catalog.useSchema(schema);
    }

    public String getCurrentDatabase() {
        return catalog.getCurrentDatabase();
    }

    public String getCurrentSchema() {
        return catalog.getCurrentSchema();
    }

    // System Information
    public ResultSet showDatabases() {
        return systemViews.queryDatabases();
    }

    public ResultSet showSchemas() {
        return systemViews.querySchemata(catalog.getCurrentDatabase());
    }

    public ResultSet showTables() {
        return systemViews.queryTables(
            catalog.getCurrentDatabase(),
            catalog.getCurrentSchema()
        );
    }

    public ResultSet showColumns(final String tableName) {
        return systemViews.queryColumns(
            catalog.getCurrentDatabase(),
            catalog.getCurrentSchema(),
            tableName
        );
    }

    public ResultSet showViews() {
        return systemViews.queryViews(
            catalog.getCurrentDatabase(),
            catalog.getCurrentSchema()
        );
    }

    public ResultSet showProcedures() {
        return systemViews.queryProcedures(
            catalog.getCurrentDatabase(),
            catalog.getCurrentSchema()
        );
    }

    public ResultSet showFunctions() {
        return systemViews.queryFunctions(
            catalog.getCurrentDatabase(),
            catalog.getCurrentSchema()
        );
    }

    // Component Access
    /**
     * Write this engine's complete state — every database with its schemas, tables and rows, views,
     * sequences (at their current positions), functions, procedures, streams with pending records,
     * tasks, stages with the files of the internal ones, roles and policies — to {@code dir}, from which
     * {@link #restoreStateFrom(Path)} can rebuild an equivalent engine. Holds the engine alone, so no statement of
     * any connection or session runs beside it. Works regardless of
     * {@code persistence.enabled}.
     */
    public void checkpointStateTo(final Path dir) throws IOException {
        final ExclusiveEngineLock held = enterExclusive();
        try {
            synchronized (this) {
                persistenceManager.checkpointTo(dir, catalog, storageEngine);
                // The files of its internal stages are part of its state, as the rows of its tables are.
                queryExecutor.copyInternalStagesTo(dir.resolve("stages"));
            }
        } finally {
            leaveExclusive(held);
        }
    }

    /**
     * Rebuild this engine's state from a {@link #checkpointStateTo(Path)} snapshot. Intended for a
     * freshly constructed engine (the template-clone pattern: migrate once, checkpoint, boot many);
     * restored functions and procedures recompile lazily from their stored source on first use.
     */
    public void restoreStateFrom(final Path dir) throws IOException, ClassNotFoundException {
        final ExclusiveEngineLock held = enterExclusive();
        try {
            synchronized (this) {
                final Set<Object> ownTemporaries = TemporaryObjects.held(catalog);
                persistenceManager.restoreFrom(dir, catalog, storageEngine);
                queryExecutor.copyInternalStagesFrom(dir.resolve("stages"));
                // What the snapshot holds TEMPORARY belonged to sessions of the engine that took it (see
                // TemporaryObjects).
                TemporaryObjects.dropAllBut(catalog, storageEngine, ownTemporaries);
            }
        } finally {
            leaveExclusive(held);
        }
    }

    /**
     * A consistent copy of one database of this engine, as a refresh of a secondary database carries it: the objects
     * that replicate and the rows its tables held at one moment, what its transactions had committed by then. The
     * engine is held alone only while references are taken - for a time that grows with the number of the
     * database's objects, not with its rows - and the copy is made of them holding nothing.
     *
     * @param databaseName the database's stored name
     * @return the copy
     * @throws dev.frostlake.persistence.DanglingReferencesException when something in the database refers to what
     *         a copy cannot hold
     */
    public DatabaseCopy copyOfDatabase(final String databaseName) {
        return replication.copyOf(databaseName);
    }

    /**
     * Replaces the content of a secondary database of this engine by a copy of its primary, as one step: a
     * statement reads the content from before the refresh or the refreshed one. What the copy no longer holds is
     * gone; the database itself - its name, owner, comment and parameters - and the privileges granted on it and on
     * what it still holds stay.
     *
     * @param databaseName the secondary database's stored name
     * @param copy         the copy
     */
    public void applyReplica(final String databaseName, final DatabaseCopy copy) {
        replication.apply(databaseName, copy);
    }

    /**
     * {@link #applyReplica}, answering what the refresh did.
     *
     * @param databaseName the secondary database's stored name
     * @param copy         the copy
     * @return how much the refresh carried and for how long it held the engine
     */
    public ReplicaRefreshOutcome refreshReplica(final String databaseName, final DatabaseCopy copy) {
        return replication.apply(databaseName, copy);
    }

    /**
     * What a secondary database holds of its primary since its last refresh by this run of the engine, which the
     * next refresh need not be sent again. Asked for by the statement that refreshes it.
     *
     * @param databaseName the secondary database's stored name
     * @return what it holds, or null where nothing is known of it
     */
    public HeldReplica heldReplica(final String databaseName) {
        return replication.held(databaseName);
    }

    /**
     * Ends a refresh whose primary stands as it stood at the refresh before: the secondary database stays as it is.
     *
     * @param databaseName the secondary database's stored name
     * @param asked        the database the refresh asked for, refused where another one has its name by now
     */
    public void replicaUnchanged(final String databaseName, final Database asked) {
        replication.unchanged(databaseName, asked);
    }

    /**
     * What the last refresh of a secondary database did, since this engine started.
     *
     * @param databaseName the secondary database's stored name
     * @return how much it carried and for how long it held the engine, or null where none ran
     */
    public ReplicaRefreshOutcome lastReplicaRefresh(final String databaseName) {
        return replication.lastOutcome(databaseName);
    }

    /**
     * Sets what is told of the steps of the copies this engine gives and the refreshes it takes.
     *
     * @param listener the listener, or null for none
     */
    public void listenToReplicaRefreshes(final ReplicaRefreshListener listener) {
        replication.listen(listener);
    }

    /** Whether the calling thread holds the engine already: a request of its own runs on it. */
    boolean heldByCurrentThread() {
        final EngineAccess held = access;
        return Thread.holdsLock(this) || held != null && held.heldByCurrentThread() || runsLent();
    }

    /** Whether the calling thread holds the engine so that no other session's statement runs. */
    boolean holdsAloneNow() {
        final ExclusiveEngineLock lock = exclusiveLock;
        return lock == null ? Thread.holdsLock(this) : lock.keepsQueriesWaiting() || Thread.holdsLock(this);
    }

    /** The lock the engine's requests are served under, or null while they run on its monitor. */
    ExclusiveEngineLock requestLock() {
        return exclusiveLock;
    }

    /** Takes the engine alone for work of its own; {@link #letAlone} gives it back. */
    ExclusiveEngineLock holdAlone() {
        return enterExclusive();
    }

    /** Gives back what {@link #holdAlone} took. */
    static void letAlone(final ExclusiveEngineLock held) {
        leaveExclusive(held);
    }

    /** The engine's snapshots and copies. */
    PersistenceManager persistence() {
        return persistenceManager;
    }

    /** What tells this run of the engine from another. */
    String lifetime() {
        return lifetime;
    }

    /** Whether the engine is replaying its write-ahead log. */
    public boolean replays() {
        return replaying;
    }

    /** Where the applied refreshes of secondary databases lie beside the write-ahead log; null without a log. */
    ReplicaRefreshFiles replicaFiles() {
        return wal == null ? null : new ReplicaRefreshFiles(walDataDir().resolve("wal-replicas"));
    }

    /**
     * Logs a refresh of a secondary database whose applied content lies in a file beside the log.
     *
     * @param database the secondary database's stored name
     * @param ref      the file's name
     * @throws IOException when the log cannot be written
     */
    void logReplicaRefresh(final String database, final String ref) throws IOException {
        // Counted among the transactions' records: a statement of an open transaction keeps how many records came
        // between it and its commit, and replays on the side of the refresh it first ran on.
        synchronized (walAppends) {
            requireLogWhole();
            final long beside = Files.size(walDataDir().resolve("wal-replicas").resolve(ref));
            wal.appendReplicaRefresh(database, ref);
            wal.noteBeside(beside);
            walAppends.incrementAndGet();
        }
        txnsSinceCheckpoint.incrementAndGet();
    }

    /**
     * A new, fully independent engine carrying a copy of this engine's complete state — databases,
     * schemas, tables with rows, views, sequences at their current positions, functions, procedures,
     * streams with pending records, tasks, stages, roles and policies. Writes to either engine are
     * invisible to the other. The copy happens in memory, but for the files of the internal stages, which
     * the clone's own stages start with copies of; use
     * {@link #checkpointStateTo(Path)} / {@link #restoreStateFrom(Path)} instead when the clone must
     * cross a process boundary — a serialized checkpoint is the only form of this engine that can.
     *
     * <p>The clone starts with a copy of this engine's configuration — its stage, security, limit and handler
     * settings — but keeps its state in memory only: it neither restores from nor writes to this engine's
     * persistence directory or write-ahead log.
     */
    public DatabaseEngine cloneInstance() throws IOException, ClassNotFoundException {
        final MemoryTableDataStore tableData = new MemoryTableDataStore();
        final CatalogSnapshot state;
        final DatabaseEngine clone = new DatabaseEngine(cloneConfig());
        final ExclusiveEngineLock held = enterExclusive();
        try {
            synchronized (this) {
                state = persistenceManager.buildState(catalog, storageEngine, tableData);
                // The clone's internal stages start with copies of this engine's files, taken with its rows.
                clone.queryExecutor.copyInternalStagesOf(queryExecutor);
            }
        } finally {
            leaveExclusive(held);
        }
        clone.persistenceManager.applyState(state, tableData, clone.catalog, clone.storageEngine);
        // The clone has none of this engine's sessions, so nothing created TEMPORARY comes with it.
        TemporaryObjects.drop(clone.catalog, clone.storageEngine, null);
        return clone;
    }

    /** A copy of this engine's configuration for a clone: every setting, but no persistence and no WAL. */
    private EngineConfig cloneConfig() {
        final Properties settings = new Properties();
        final Properties own = config.getProperties();
        for (final String key : own.stringPropertyNames()) {
            settings.setProperty(key, own.getProperty(key));
        }
        settings.setProperty(EngineConfig.PROP_DATA_DIRECTORY, "");
        settings.setProperty(EngineConfig.PROP_PERSISTENCE_ENABLED, "false");
        settings.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "false");
        // A clone carries this engine's identity and does not answer for the account in its place.
        settings.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        return new EngineConfig(settings);
    }

    /** This engine's effective configuration (read-only introspection, e.g. by embedders and tests). */
    public EngineConfig getConfig() {
        return config;
    }

    /**
     * Bind the session's JSON_INDENT so displayed variants use its width for this statement. The HTTP
     * wire binds it again while it renders a statement's rows, which happens after the statement's own
     * scope has closed; the caller clears it with {@link VariantJsonFormat#clearSessionScope}.
     */
    public void bindJsonIndent() {
        final Object indent = securityManager != null
            ? securityManager.getSessionContext().getSessionParameter("JSON_INDENT") : null;
        if (indent == null) {
            // A session that sets none lays its values out at its front end's default width, else the engine's own.
            final Integer fallback = securityManager != null
                ? securityManager.getSessionContext().getDefaultJsonIndent() : null;
            if (fallback != null) {
                VariantJsonFormat.beginSessionScope(fallback.intValue());
            } else {
                VariantJsonFormat.clearSessionScope();
            }
            return;
        }
        try {
            // The parameter takes any 32-bit number; the layout uses the widths from none to sixteen.
            VariantJsonFormat.beginSessionScope(
                Math.max(0, Math.min(VariantJsonFormat.WIDEST_INDENT, Integer.parseInt(indent.toString().trim()))));
        } catch (final NumberFormatException notANumber) {
            VariantJsonFormat.clearSessionScope();
        }
    }

    /**
     * The sessions of this engine that SYSTEM$ABORT_SESSION can end. A front end that serves sessions of its own
     * registers each under the number CURRENT_SESSION() answers there.
     */
    public SessionDirectory getSessionDirectory() {
        return queryExecutor.getSessionDirectory();
    }

    /** The query-result cache backing RESULT_SCAN and LAST_QUERY_ID. */
    public QueryResultCache getQueryResultCache() {
        return queryExecutor.getResultCache();
    }

    /**
     * The ID of the statement this engine's session ran last, a failed one included: what LAST_QUERY_ID() answers.
     *
     * @return the ID, or null before any statement
     */
    public String lastQueryId() {
        return queryExecutor.getResultCache().getLastQueryId();
    }

    public Catalog getCatalog() {
        return catalog;
    }

    /**
     * A routine's imports as its handler loader reads them: a file an internal named stage keeps is given by its
     * local path.
     *
     * @param imports the imports a routine keeps
     * @return the imports, in the same order
     */
    public List<String> localImports(final List<String> imports) {
        return queryExecutor.localImports(imports);
    }

    /** Resolver for s3:// (and S3-backed @stage) references to local files — see {@link S3PathResolver}. */
    public S3PathResolver getS3PathResolver() {
        return queryExecutor.getS3PathResolver();
    }

    public QueryExecutor getExecutor() {
        return queryExecutor;
    }

    public StorageEngine getStorageEngine() {
        return storageEngine;
    }

    public FunctionRegistry getFunctionRegistry() {
        return functionRegistry;
    }

    public TransactionManager getTransactionManager() {
        return transactionManager;
    }

    public SystemViews getSystemViews() {
        return systemViews;
    }

    // Stream and Task Management
    public void startTaskScheduler() {
        taskScheduler.start();
    }

    public void stopTaskScheduler() {
        taskScheduler.stop();
    }

    public StreamManager getStreamManager() {
        return streamManager;
    }

    public TaskScheduler getTaskScheduler() {
        return taskScheduler;
    }

    // Security Management
    public SecurityManager getSecurityManager() {
        return securityManager;
    }

    public SessionContext getSessionContext() {
        return sessionContext;
    }

    /**
     * Makes a user the one the engine's sessions run as: CURRENT_USER() names it - the engine's own SYSTEM session
     * names the configured user - and no role the user may not use stays in use, the former session's primary role
     * included, which gives way to PUBLIC until the embedder names the user's with setCurrentRole. A session of the
     * user starts with the secondary roles its DEFAULT_SECONDARY_ROLES names: ('ALL'), the default a user keeps until
     * a statement writes another, puts every role granted to the user in use, () none (documented). Switching to
     * SYSTEM, or to a name no user has, leaves the roles as they are.
     *
     * @param username the user's name
     */
    public void setCurrentUser(final String username) {
        sessionContext.setCurrentUser(username);
        final User user = username == null || !catalog.hasUser(username) ? null : catalog.getUser(username);
        sessionContext.setDisplayUser(username == null || "SYSTEM".equalsIgnoreCase(username) ? config.getDefaultUser()
            : user != null ? user.getName() : username);
        if (user == null) {
            return;
        }
        dropRolesTheUserMayNotUse();
        catalog.useSecondaryRoles(user.getDefaultSecondaryRoles().contains("\"ALL\"")
            ? null : Collections.singletonList("NONE"));
    }

    /**
     * Puts down every role in force that the session's user may not use, the primary role included, which gives way to
     * PUBLIC: what a switch of user does to the roles of the session in force - the engine's own, or a JDBC
     * connection's while its statement runs (see {@link #setCurrentUser}).
     */
    public void dropRolesTheUserMayNotUse() {
        final String former = sessionContext.getCurrentRole();
        for (final String role : new ArrayList<>(sessionContext.getActiveRoles())) {
            if (!catalog.mayActivate(role)) {
                sessionContext.removeActiveRole(role);
            }
        }
        if (former != null && !catalog.mayActivate(former)) {
            sessionContext.setCurrentRole("PUBLIC");
        }
    }

    /**
     * Makes a role the session's primary one, named in any case: the role's own name when one answers to it as
     * given, the name in upper case otherwise. The primary role it replaces stops acting for the session, as after
     * USE ROLE, unless the secondary roles in use name it.
     *
     * @param roleName the role's name
     */
    public void setCurrentRole(final String roleName) {
        sessionContext.useRole(catalog.resolveRoleName(roleName));
    }

    public String getCurrentUser() {
        return sessionContext.getCurrentUser();
    }

    public String getCurrentRole() {
        return sessionContext.getCurrentRole();
    }

    /**
     * Discard everything created TEMPORARY as the engine shuts down, whatever session created it (see
     * {@link TemporaryObjects}).
     */
    private void dropTemporaryObjects() {
        TemporaryObjects.drop(catalog, storageEngine, null);
        queryExecutor.discardTemporaryStageFiles(null);
    }

    /**
     * Discard what a session created TEMPORARY, as that session ends: its tables, views, functions and procedures
     * go with it, and a later session finds the names free. The caller holds whatever keeps other statements out,
     * as it does for a statement.
     *
     * @param sessionNumber the number CURRENT_SESSION() answered in the session that ended
     * @return how many objects were dropped
     */
    /**
     * Whether a session that ends has anything created TEMPORARY to take with it. The caller holds whatever keeps
     * the catalog still, as a statement that reads does.
     *
     * @param sessionNumber the number CURRENT_SESSION() answered in the session
     * @return true where {@link #dropTemporaryObjectsOf} would drop an object or delete a file
     */
    public boolean holdsTemporaryObjectsOf(final long sessionNumber) {
        return TemporaryObjects.holds(catalog, sessionNumber)
            || queryExecutor.holdsTemporaryStageFiles(sessionNumber);
    }

    /**
     * The databases that hold anything a session created TEMPORARY.
     *
     * @param sessionNumber the session's number
     * @return their names, as the catalog holds them
     */
    public List<String> databasesHoldingTemporaryObjectsOf(final long sessionNumber) {
        return TemporaryObjects.databasesHolding(catalog, sessionNumber);
    }

    /**
     * Drops what one database holds of the temporary objects a session created.
     *
     * @param sessionNumber the session's number
     * @param database      the database, as the catalog holds its name
     * @return how many objects were dropped
     */
    public int dropTemporaryObjectsOf(final long sessionNumber, final String database) {
        return TemporaryObjects.dropIn(catalog, storageEngine, sessionNumber, database);
    }

    /**
     * Whether a session left files on temporary stages.
     *
     * @param sessionNumber the session's number
     * @return true where it did
     */
    public boolean holdsTemporaryStageFilesOf(final long sessionNumber) {
        return queryExecutor.holdsTemporaryStageFiles(sessionNumber);
    }

    /**
     * Discards the files a session left on temporary stages.
     *
     * @param sessionNumber the session's number
     */
    public void discardTemporaryStageFilesOf(final long sessionNumber) {
        queryExecutor.discardTemporaryStageFiles(Long.valueOf(sessionNumber));
    }

    public int dropTemporaryObjectsOf(final long sessionNumber) {
        final int dropped = TemporaryObjects.drop(catalog, storageEngine, Long.valueOf(sessionNumber));
        queryExecutor.discardTemporaryStageFiles(Long.valueOf(sessionNumber));
        return dropped;
    }

    /**
     * The transactions write-ahead-log recovery could not re-apply when this engine started, in log order. Each was
     * rolled back and recovery went on with the rest, so the engine holds everything committed except these.
     * Empty when recovery re-applied everything, or when the log is off. With
     * {@code durability.walReplayStrict} an engine refuses to start instead of starting without them.
     *
     * @return the failures, unmodifiable
     */
    public List<WalReplayFailure> getWalReplayFailures() {
        return Collections.unmodifiableList(new ArrayList<>(walReplayFailures));
    }

    /**
     * Shuts the engine down and releases its resources. Statements other threads still run may end for a few seconds
     * and are canceled then; the rest is done holding the engine alone, so that what is saved is no statement's half.
     * A statement that reaches the engine afterwards, one that waited for it meanwhile included, is refused. An engine
     * shuts down once: a call after that does nothing, and one made while another thread shuts the engine down
     * returns once that has.
     */
    public void shutdown() {
        try {
            shutDown();
        } finally {
            if (stopped) {
                letGoOfTheDirectory();
            }
        }
    }

    /** {@link #shutdown}, but for the data directory, which is let go once the logs are closed. */
    private void shutDown() {
        if (stopped) {
            // The log is closed and the last save written: neither is done a second time.
            return;
        }
        logger.info("Shutting down Frostlake SQL Engine");
        // No other engine of this process replicates from an engine that stops.
        ReplicationPeers.unregister(this);
        // A statement waiting for another session's table lock ends rather than waiting on (TableLockWait).
        transactionManager.shutDown();

        // Stop task scheduler
        if (taskScheduler.isRunning()) {
            taskScheduler.stop();
        }
        final boolean saves = config.isPersistenceEnabled() && !config.isWalEnabled();
        if (saves) {
            // Before the engine is taken, which a save that still writes holds.
            persistenceManager.stopAutoSave();
        }
        if (!queryExecutor.awaitStatements(SHUTDOWN_GRACE_MILLIS, SHUTDOWN_LIMIT_MILLIS)) {
            // Nothing can be read whole beside it. The log holds every commit, and a snapshot directory its last save.
            logger.error("A statement did not end: the engine stops without {}",
                saves ? "saving what changed since the last save" : "a last checkpoint");
            stopped = true;
            closeLogs();
            return;
        }
        final ExclusiveEngineLock held = enterExclusive();
        try {
            synchronized (this) {
                if (stopped) {
                    // Another thread shut the engine down while this one waited for it.
                    return;
                }
                try {
                    shutDownAlone(saves);
                } finally {
                    // Set holding the engine: whatever waited for it meanwhile is refused when its turn comes.
                    stopped = true;
                }
            }
        } finally {
            leaveExclusive(held);
        }
        logger.info("Frostlake SQL Engine shut down");
    }

    /** {@link #shutdown}'s work, holding the engine. */
    private void shutDownAlone(final boolean saves) {
        if (transactionManager.hasActiveTransaction()) {
            try {
                transactionManager.rollback();
            } catch (final Exception e) {
                logger.error("Error rolling back active transaction during shutdown", e);
            }
        }

        if (wal != null) {
            // A checkpoint still owed is written now, while the log is open, unless a transaction holds it off.
            payOwedCheckpoint();
            if (config.isWalCheckpointAuto() && (owesACheckpoint()
                    // Not over a log that holds what recovery could not re-apply: a later start may.
                    || walReplayFailures.isEmpty() && checkpointRule.paysAtShutdown(wal.bytesSinceCheckpoint()))) {
                checkpointAlone(true);
            }
        }
        closeLogs();

        dropTemporaryObjects();

        // Save catalog before shutdown (snapshot-persistence mode only: with the WAL on, the log
        // already holds everything committed and startup ignores snapshot persistence anyway).
        if (saves) {
            try {
                persistenceManager.saveCatalog(catalog, storageEngine);
                logger.info("Catalog saved to: {}", config.getPersistenceDirectory());
            } catch (final Exception e) {
                logger.error("Failed to save catalog during shutdown", e);
            }
        }

        // An engine whose data ends with it deletes its own stage root: its stages' files and those it set aside.
        queryExecutor.releaseSetAsideStages();
    }

    /** Whether work the log does not hold still waits for a checkpoint, held off by a transaction left open. */
    private boolean owesACheckpoint() {
        synchronized (owingTransactions) {
            return checkpointOwed.get() || !owingTransactions.isEmpty();
        }
    }

    private void closeLogs() {
        if (wal != null) {
            wal.close();
        }
        if (pointLog != null) {
            pointLog.close();
        }
    }

}
