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

package dev.frostlake.task;

import dev.frostlake.PeriodicJob;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.commands.NewDataReads;
import dev.frostlake.executor.commands.TargetLag;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.AlertExecution;
import dev.frostlake.metastore.model.AlertState;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.DynamicTableRefresh;
import dev.frostlake.metastore.model.NewDataWatch;
import dev.frostlake.metastore.model.RefreshTrigger;
import dev.frostlake.metastore.model.RefreshTriggers;
import dev.frostlake.metastore.model.ScheduleType;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.State;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.TaskExecution;
import dev.frostlake.metastore.model.TaskExecutionState;
import dev.frostlake.metastore.model.TaskState;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.transaction.EngineLockRelease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Schedules and executes tasks
 */
public class TaskScheduler {

    private static final Logger logger = LoggerFactory.getLogger(TaskScheduler.class);

    private final Catalog catalog;
    private ScheduledExecutorService scheduler;
    private final Map<String, ScheduledFuture<?>> scheduledTasks;
    // The task each armed task timer runs, by scheduler key: the very object, so a timer of a task since dropped
    // or replaced under the same name is told apart from the task the catalog holds now.
    private final Map<String, ArmedTask> armedTasks = new ConcurrentHashMap<>();
    // The alert each armed alert timer evaluates, by scheduler key, likewise the very object.
    private final Map<String, Alert> armedAlerts = new ConcurrentHashMap<>();
    private final TaskExecutor taskExecutor;
    private volatile boolean running;
    /** Whether the engine replays its write-ahead log (see {@link #setRecovering}). */
    private volatile boolean recovering;

    // The live generation of each armed CRON task. A CRON timer is one-shot and re-arms after its
    // run, but only while its generation is still the task's current one — a SUSPEND or a second
    // RESUME in between retires it, so no stale timer outlives the state change.
    private final Map<String, Long> cronGenerations = new ConcurrentHashMap<>();
    private final Object armLock = new Object();
    // What each armed timer runs when it falls due, by scheduler key.
    private final Map<String, Runnable> armedRuns = new ConcurrentHashMap<>();
    private long lastGeneration;

    // Tasks currently executing, for the ALLOW_OVERLAPPING_EXECUTION=FALSE guard.
    private final Set<String> runningTasks = ConcurrentHashMap.newKeySet();
    // The task whose body is executing on this thread — read by SYSTEM$SET_RETURN_VALUE /
    // SYSTEM$GET_PREDECESSOR_RETURN_VALUE / SYSTEM$CURRENT_USER_TASK_NAME.
    private static final ThreadLocal<Task> CURRENT_TASK = new ThreadLocal<>();
    // The scheduler key of that task, for the log of what its body runs.
    private static final ThreadLocal<String> CURRENT_KEY = new ThreadLocal<>();
    // The configuration of the graph run executing on this thread — the root's CONFIG with an EXECUTE TASK …
    // USING CONFIG merged over it — read by SYSTEM$GET_TASK_GRAPH_CONFIG in every task of the run.
    private static final ThreadLocal<String> CURRENT_GRAPH_CONFIG = new ThreadLocal<>();
    // The attempt of its graph run the runs a retry starts on this thread belong to; unset, a run is attempt 1.
    private static final ThreadLocal<Integer> CURRENT_ATTEMPT = new ThreadLocal<>();
    /** The user the graph run on this thread is scheduled by: who ran EXECUTE TASK, or who resumed the root. */
    private static final ThreadLocal<String> SCHEDULED_BY = new ThreadLocal<>();
    /**
     * How often a running scheduler looks for dynamic tables whose target lag has passed and for alerts on new data
     * whose table took new rows.
     */
    private static final long SWEEP_SECONDS = 10L;
    /** The pool whose thread the current one is, or null on a thread no pool of a scheduler started. */
    private static final ThreadLocal<TimerPool> OWN_POOL = new ThreadLocal<>();
    /** The most threads the pool keeps: its own and one for each run that waits for a lock, as far as this goes. */
    private volatile int mostTimerThreads = EngineConfig.DEFAULT_TASKS_MAX_THREADS;
    /** The running scheduler's look for due dynamic tables and alerts on new data, or null while stopped. */
    private ScheduledFuture<?> sweep;
    /** Which due dynamic tables a sweep refreshes in one hold of the engine. */
    private final SweepHolds sweepHolds = new SweepHolds();
    /** What is told of the sweeps as they go, or null. */
    private volatile DynamicTableSweepListener sweepListener;

    /** The task whose body is executing on the current thread, or null outside a task run. */
    public static Task currentTask() {
        return CURRENT_TASK.get();
    }

    /** The scheduler key of the task whose body is executing on the current thread, or null outside a task run. */
    public static String currentTaskKey() {
        return CURRENT_KEY.get();
    }

    /**
     * The statement the calling thread replays from the write-ahead log ran in a task's body: what it asks of its task
     * - its name, its graph's configuration, what its predecessor returned, who it runs as - is answered as inside it,
     * until {@link #leaveReplayedTask}.
     *
     * @param key    the task's scheduler key
     * @param config the configuration of the graph run, or null
     */
    public void enterReplayedTask(final String key, final String config) {
        final Schema schema = schemaOrNull(key);
        final String name = QualifiedName.parse(key).last();
        Task task = null;
        for (final Task held : schema == null ? new ArrayList<Task>() : schema.getTasks()) {
            if (held.getName().equals(name)) {
                task = held;
            }
        }
        // A task its own body dropped before the statement still names it.
        CURRENT_TASK.set(task != null ? task : new Task(name, null, null, null, null));
        CURRENT_KEY.set(key);
        CURRENT_GRAPH_CONFIG.set(config);
    }

    /** The statement {@link #enterReplayedTask} was called for has replayed. */
    public void leaveReplayedTask() {
        CURRENT_TASK.remove();
        CURRENT_KEY.remove();
        CURRENT_GRAPH_CONFIG.remove();
    }

    /** The configuration of the graph run executing on the current thread, or null when it has none. */
    public static String currentGraphConfig() {
        return CURRENT_GRAPH_CONFIG.get();
    }

    public TaskScheduler(final Catalog catalog, final TaskExecutor taskExecutor) {
        this.catalog = catalog;
        this.taskExecutor = taskExecutor;
        this.scheduler = newSchedulerPool(mostTimerThreads);
        this.scheduledTasks = new ConcurrentHashMap<>();
        this.running = false;
    }

    /**
     * A fresh timer pool. Daemon threads: an engine that is never shut down must not keep the JVM
     * alive. Built by a factory rather than inline because {@link #stop()} shuts the pool down
     * permanently, so a later {@link #start()} needs a new one.
     */
    private static ScheduledExecutorService newSchedulerPool(final int mostThreads) {
        final TimerPool[] pool = new TimerPool[1];
        pool[0] = new TimerPool(mostThreads, new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable r) {
                final Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        OWN_POOL.set(pool[0]);
                        r.run();
                    }
                }, "frostlake-task-scheduler");
                t.setDaemon(true);
                return t;
            }
        });
        return pool[0];
    }

    /**
     * Bounds the threads the timers fire on, the ones kept for runs that wait for a lock included
     * ({@code tasks.maxThreads}): past the bound a run that comes to wait waits on the thread it runs on.
     *
     * @param most the most threads; never fewer than the four the timers start with
     */
    public void boundTimerThreads(final int most) {
        mostTimerThreads = most;
        if (scheduler instanceof TimerPool) {
            ((TimerPool) scheduler).boundThreads(most);
        }
    }

    /**
     * What a scheduled run gives up while it waits for a lock another session's transaction holds, with a thread
     * more in the pool for as long as the wait lasts where the run is on one of the pool's threads: the wait may
     * last as long as that transaction stays open, and as many waiting runs as the pool has threads would keep
     * every other timer - the other tasks' and alerts', the dynamic tables' sweep - from firing meanwhile. The
     * pool keeps no more threads than its bound, however many runs wait (see {@link TimerPool}).
     *
     * @param release what the run gives up while it waits
     * @return the same, sparing the pool the waiting thread
     */
    public EngineLockRelease sparingTimers(final EngineLockRelease release) {
        final TimerPool pool = OWN_POOL.get();
        if (pool == null) {
            return release;
        }
        return new EngineLockRelease() {
            private boolean waits;

            @Override
            public void release() {
                // Before the engine is given up, and back only once it is held again: whoever sees the run wait
                // sees the thread spared for it.
                if (!waits) {
                    waits = true;
                    pool.runWaits();
                }
                release.release();
            }

            @Override
            public void pause(final long millis) throws InterruptedException {
                release.pause(millis);
            }

            @Override
            public void reacquire() {
                try {
                    release.reacquire();
                } finally {
                    if (waits) {
                        waits = false;
                        pool.runGoesOn();
                    }
                }
            }

            @Override
            public boolean sharesOnly() {
                return release.sharesOnly();
            }

            @Override
            public boolean givesAllUp() {
                return release.givesAllUp();
            }
        };
    }

    /** How many threads the pool keeps for its timers now: more while runs wait for locks on some of them. */
    int timerThreads() {
        return scheduler instanceof ThreadPoolExecutor ? ((ThreadPoolExecutor) scheduler).getCorePoolSize() : 0;
    }

    /** The most threads the pool has had at one time since it was made. */
    int mostTimerThreadsStarted() {
        return scheduler instanceof ThreadPoolExecutor ? ((ThreadPoolExecutor) scheduler).getLargestPoolSize() : 0;
    }

    /** How many runs wait for a lock on a thread of the pool now, the ones past its bound included. */
    int waitingRuns() {
        return scheduler instanceof TimerPool ? ((TimerPool) scheduler).waitingRuns() : 0;
    }

    /**
     * The scheduler key for a task: {@code DB.SCHEMA.TASK}, each part the object's own name, one that holds a dot
     * quoted, so the key reads back to the same three parts (see {@link QualifiedName}). Every path that arms or
     * cancels a task must build it the same way, or a later SUSPEND cancels nothing because it looks
     * up a key that RESUME never wrote. Shared by {@code ALTER TASK … RESUME/SUSPEND} and by
     * {@link #start()}'s arming scan.
     */
    public static String schedulerKey(final String databaseName, final String schemaName, final String taskName) {
        return QualifiedName.key(databaseName, schemaName, taskName);
    }

    /**
     * Start the scheduler and arm every task already in the STARTED state.
     *
     * <p>The scan matters because a task can reach STARTED without anyone calling
     * {@link #resumeTask}: a snapshot restore writes the state straight onto the model
     * ({@code CatalogSnapshotReader}), so a task that was running when the engine was persisted comes
     * back STARTED but unarmed, and would never fire again until it was manually RESUMEd. Arming here
     * makes "it was running before the restart" survive the restart.
     *
     * <p>Still OPT-IN for an engine inside an application — nothing starts the scheduler at engine boot, so an
     * embedded engine spawns no timer threads unless the embedder asks for them ({@code tasks.autostart}, or
     * {@code startTaskScheduler()}) or a RESUME of a task or an alert lazy-starts it. A dynamic table starts
     * nothing: on such an engine its target lag passes unanswered until the scheduler runs. The server of its own
     * process asks for the scheduler as it starts (see {@code ServerArguments}).
     */
    public void start() {
        if (running) {
            return;
        }
        // A previous stop() shut the pool down for good; a restart needs a fresh one, or every
        // scheduleAtFixedRate below would be rejected.
        if (scheduler.isShutdown()) {
            scheduler = newSchedulerPool(mostTimerThreads);
        }
        running = true;
        armStartedTasks();
        armStartedAlerts();
        // Each a job of its own, so that a round of the one that fails leaves the other's to run.
        final Runnable tables = new PeriodicJob("The dynamic tables' sweep", new Runnable() {
            @Override
            public void run() {
                sweepDynamicTables();
            }
        });
        final Runnable alerts = new PeriodicJob("The sweep of the alerts on new data", new Runnable() {
            @Override
            public void run() {
                sweepNewDataAlerts();
            }
        });
        sweep = scheduler.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                tables.run();
                alerts.run();
            }
        }, SWEEP_SECONDS, SWEEP_SECONDS, TimeUnit.SECONDS);
        logger.info("Task scheduler started");
    }

    /**
     * Says whether the engine is recovering from its write-ahead log. A RESUME the replay runs again was asked of an
     * engine that has ended: it leaves its task or alert started, as a restored snapshot does, and starts nothing.
     * What the engine is asked once it has recovered - {@code tasks.autostart}, {@code startTaskScheduler()}, a
     * RESUME - arms them.
     *
     * @param recovers true while the log is replayed
     */
    public void setRecovering(final boolean recovers) {
        this.recovering = recovers;
    }

    /**
     * One round of the dynamic tables' sweep: refreshes the tables that are due, holding the engine as a scheduled
     * run does, where a look that shares the engine finds any.
     */
    void sweepDynamicTables() {
        sweepDynamicTables(null);
    }

    /**
     * {@link #sweepDynamicTables()} judging the lags at an instant.
     *
     * <p>The engine is held alone once for each due table, for its refresh and those of the dynamic tables it reads,
     * which are part of it; due tables that read a common dynamic table share one hold (see {@link SweepHolds}).
     * Between two holds the sweep holds nothing and stands behind the statements that waited for the engine
     * meanwhile, so a session's statement waits for one table's refresh at most, not for every due table's.
     *
     * @param at the instant, or null for the instant of each look
     */
    public void sweepDynamicTables(final Instant at) {
        // Looked at sharing the engine: the sweep comes round every few seconds, and takes the engine alone,
        // which every session's statement waits for, only where a table is due.
        final List<DueDynamicTable> due = new ArrayList<>();
        taskExecutor.runLooking(new Runnable() {
            @Override
            public void run() {
                due.addAll(dueDynamicTables(at != null ? at : Instant.now()));
                sweepHolds.keepOnly(heldDynamicTables());
            }
        });
        boolean first = true;
        for (final List<DueDynamicTable> together : sweepHolds.of(due)) {
            if (!first) {
                taskExecutor.standBehindWaiting();
            }
            first = false;
            taskExecutor.runRefreshing(new Runnable() {
                @Override
                public void run() {
                    refreshHeld(together, at != null ? at : Instant.now());
                }
            });
        }
    }

    /**
     * Sets what is told of the sweeps as they go.
     *
     * @param listener the listener, or null for none
     */
    void listenToSweeps(final DynamicTableSweepListener listener) {
        sweepListener = listener;
    }

    /**
     * Refreshes every dynamic table whose target lag has passed since its last refresh — or, for one that never
     * refreshed, since it was created — as the account's scheduler does. A suspended table and one whose lag is
     * DOWNSTREAM wait: a DOWNSTREAM table refreshes when a table that reads it does (live-verified). A running
     * scheduler looks every few seconds; a caller may look at any instant, and holds the engine for all of them
     * as it holds it for the call.
     *
     * @param now the instant to judge the lags at
     * @return how many tables refreshed
     */
    public int refreshDueDynamicTables(final Instant now) {
        int refreshed = 0;
        for (final DueDynamicTable due : dueDynamicTables(now)) {
            if (refreshScheduled(due)) {
                refreshed++;
            }
        }
        return refreshed;
    }

    /**
     * The refreshes of one hold of a sweep, run holding the engine: each of its tables that is due still. A
     * statement that ran since the sweep's look may have dropped, replaced, suspended or refreshed one, which then
     * waits for the sweep that finds it due.
     *
     * @param together the due tables of the hold, in the order the sweep found them
     * @param now      the instant to judge the lags at
     */
    private void refreshHeld(final List<DueDynamicTable> together, final Instant now) {
        // Judged once, before the first: as where every due table is refreshed in one hold, a table that an earlier
        // one's refresh has refreshed with it since is refreshed for itself all the same.
        final Map<DynamicTable, DueDynamicTable> dueStill = new IdentityHashMap<>();
        for (final DueDynamicTable due : dueDynamicTables(now)) {
            dueStill.put(due.getTable(), due);
        }
        for (final DueDynamicTable found : together) {
            // Where the catalog holds it now: its schema or its database may have been renamed since the look.
            final DueDynamicTable due = dueStill.get(found.getTable());
            // A refresh before it in the hold may have let the engine go while it computed: a statement that ran
            // then may have dropped, replaced, moved or suspended this one.
            if (due != null && standsToRefresh(due)) {
                refreshScheduled(due);
            }
        }
    }

    /** Whether the catalog holds a due table still where it was found due, and it is not suspended. */
    private boolean standsToRefresh(final DueDynamicTable due) {
        try {
            final Database database = catalog.databaseExact(due.getDatabase());
            final Schema schema = database == null ? null : database.schemaExact(due.getSchema());
            return schema != null && schema.hasDynamicTable(due.getName())
                && schema.getDynamicTable(due.getName()) == due.getTable()
                && due.getTable().getState() != State.SUSPENDED;
        } catch (final RuntimeException gone) {
            return false;
        }
    }

    /**
     * One due table's scheduled refresh. A refresh that fails is logged, and the other due tables' go on.
     *
     * @return whether the table refreshed
     */
    private boolean refreshScheduled(final DueDynamicTable due) {
        final Map<DynamicTable, DynamicTableRefresh> before = lastRefreshes();
        boolean refreshed = false;
        try {
            refreshOnSchedule(due.getDatabase(), due.getSchema(), due.getName(), due.getOwner(),
                due.getTable().isInteractive() ? "INTERACTIVE" : "DYNAMIC");
            refreshed = true;
        } catch (final RuntimeException | Error failed) {
            logger.warn("Scheduled refresh of dynamic table {}.{}.{} failed: {}", due.getDatabase(), due.getSchema(),
                due.getName(), failed.getMessage());
        }
        // The tables that refreshed meanwhile are the ones its refresh reads: the engine is held for it.
        final Set<DynamicTable> with = Collections.newSetFromMap(new IdentityHashMap<DynamicTable, Boolean>());
        for (final Map.Entry<DynamicTable, DynamicTableRefresh> last : lastRefreshes().entrySet()) {
            if (last.getKey() != due.getTable() && last.getValue() != before.get(last.getKey())) {
                with.add(last.getKey());
            }
        }
        sweepHolds.learned(due.getTable(), with, refreshed);
        final DynamicTableSweepListener listener = sweepListener;
        if (listener != null) {
            listener.refreshed(due.getDatabase(), due.getSchema(), due.getName());
        }
        return refreshed;
    }

    /** The dynamic tables due a refresh at an instant, in the order the catalog holds them. */
    private List<DueDynamicTable> dueDynamicTables(final Instant now) {
        final List<DueDynamicTable> due = new ArrayList<>();
        for (final Database database : catalog.getAllDatabases()) {
            if (database.getReplicaOf() != null) {
                // A secondary database's dynamic tables hold what its last refresh brought, and are not refreshed.
                continue;
            }
            for (final Schema schema : database.getAllSchemas()) {
                for (final DynamicTable table : new ArrayList<>(schema.getDynamicTables())) {
                    if (isDue(table, now)) {
                        due.add(new DueDynamicTable(database.getName(), schema.getName(), table.getOwner(), table));
                    }
                }
            }
        }
        return due;
    }

    /** Every dynamic table the catalog holds. */
    private List<DynamicTable> heldDynamicTables() {
        final List<DynamicTable> held = new ArrayList<>();
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                held.addAll(schema.getDynamicTables());
            }
        }
        return held;
    }

    /** The last refresh each dynamic table of the catalog keeps, by the very table; none for one that keeps none. */
    private Map<DynamicTable, DynamicTableRefresh> lastRefreshes() {
        final Map<DynamicTable, DynamicTableRefresh> last = new IdentityHashMap<>();
        for (final DynamicTable table : heldDynamicTables()) {
            final DynamicTableRefresh refresh = table.lastRefresh();
            if (refresh != null) {
                last.put(table, refresh);
            }
        }
        return last;
    }

    /** Whether a dynamic table's target lag has passed since its last refresh, or since it was created. */
    private static boolean isDue(final DynamicTable table, final Instant now) {
        final long lag = TargetLag.seconds(table.getTargetLag());
        if (lag < 0 || table.getState() == State.SUSPENDED) {
            return false;
        }
        final Instant since = table.getLastRefreshedTime() != null ? table.getLastRefreshedTime()
            : table.getCreatedTime();
        return since != null && !since.plusSeconds(lag).isAfter(now);
    }

    /** One scheduled refresh, as a session of its own in the table's home that acts with the table owner's role. */
    private void refreshOnSchedule(final String database, final String schema, final String table,
                                   final String owner, final String kind) {
        final String[] priorScope = catalog.currentSessionScope();
        catalog.beginSessionScope(database, schema);
        // The refresh, and those of the tables it reads first, are the schedule's (see RefreshTriggers).
        final RefreshTrigger trigger = RefreshTriggers.begin(RefreshTrigger.SCHEDULED);
        try {
            taskExecutor.runAsOwner(new Runnable() {
                @Override
                public void run() {
                    taskExecutor.execute("ALTER " + kind + " TABLE " + quoted(database) + "." + quoted(schema) + "."
                        + quoted(table) + " REFRESH");
                }
            }, null, owner);
        } finally {
            RefreshTriggers.end(trigger);
            catalog.restoreSessionScope(priorScope);
        }
    }

    /** A name as a quoted identifier, which names it exactly. */
    private static String quoted(final String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    /**
     * One round of the alerts on new data: evaluates every started one whose table or view took new rows since it was
     * last evaluated, holding the engine as a scheduled run does, where a look that shares the engine finds any.
     */
    void sweepNewDataAlerts() {
        final boolean[] due = new boolean[1];
        taskExecutor.runLooking(new Runnable() {
            @Override
            public void run() {
                due[0] = !dueNewDataAlerts().isEmpty();
            }
        });
        if (!due[0]) {
            return;
        }
        taskExecutor.runScheduled(new Runnable() {
            @Override
            public void run() {
                for (final Map.Entry<Alert, Schema> held : dueNewDataAlerts().entrySet()) {
                    evaluateNewData(held.getValue(), held.getKey());
                }
            }
        });
    }

    /** The started alerts on new data whose source took new rows or was replaced, each with its schema. */
    private Map<Alert, Schema> dueNewDataAlerts() {
        final Map<Alert, Schema> due = new LinkedHashMap<>();
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final Alert alert : new ArrayList<>(schema.getAlerts())) {
                    final NewDataWatch watch = alert.getNewDataWatch();
                    if (alert.getState() == AlertState.STARTED && watch != null
                            && (watch.getArrivals().getUnconsumedCount() > 0
                                || NewDataReads.replaced(catalog, watch))) {
                        due.put(alert, schema);
                    }
                }
            }
        }
        return due;
    }

    private void evaluateNewData(final Schema schema, final Alert alert) {
        try {
            if (NewDataReads.replaced(catalog, alert.getNewDataWatch())) {
                watchNewData(schema.getDatabaseName(), schema.getName(), alert, true);
            }
            final NewDataWatch watch = alert.getNewDataWatch();
            // The commits there now, one evaluation for each: what the action itself adds waits for the next round.
            final long commitsTo = watch.getArrivals().recordCount();
            while (alert.getNewDataWatch() == watch && watch.getArrivals().getUnconsumedCount() > 0) {
                new AlertRunner(catalog, taskExecutor).run(schema.getDatabaseName(), schema.getName(), alert,
                    AlertRunner.TRIGGER);
                if (watch.getArrivals().getCurrentOffset() >= commitsTo) {
                    break;
                }
            }
        } catch (final RuntimeException failure) {
            logger.error("Alert {} evaluation failed: {}", schema.qualifiedName(alert.getName()),
                failure.getMessage());
        }
    }

    /** Starts watching the table or the view an alert on new data reads: the rows that arrive from now on are new. */
    private void watchNewData(final String database, final String schema, final Alert alert, final boolean replaced) {
        final String[] prior = catalog.currentSessionScope();
        catalog.beginSessionScope(database, schema);
        try {
            final NewDataWatch watch = taskExecutor.watchNewData(alert.getName(), alert.getCondition(), replaced);
            if (watch != null) {
                alert.setNewDataWatch(watch);
            }
        } catch (final RuntimeException unwatched) {
            logger.warn("The new data of alert {}.{}.{} cannot be followed: {}", database, schema, alert.getName(),
                unwatched.getMessage());
        } finally {
            catalog.restoreSessionScope(prior);
        }
    }

    /** Arm every STARTED task in the catalog that is not already scheduled. */
    private void armStartedTasks() {
        for (final Map.Entry<Task, String> held : heldTasks().entrySet()) {
            if (held.getKey().getState() == TaskState.STARTED) {
                // An armed task keeps its timer: scheduleTask stacks no second one.
                scheduleTask(held.getValue(), held.getKey());
            }
        }
    }

    /** Every task the catalog holds, by identity, with its scheduler key. */
    private Map<Task, String> heldTasks() {
        final Map<Task, String> held = new IdentityHashMap<>();
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final Task task : new ArrayList<>(schema.getTasks())) {
                    held.put(task, schedulerKey(database.getName(), schema.getName(), task.getName()));
                }
            }
        }
        return held;
    }

    /** Every alert the catalog holds, by identity, with its scheduler key. */
    private Map<Alert, String> heldAlerts() {
        final Map<Alert, String> held = new IdentityHashMap<>();
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final Alert alert : new ArrayList<>(schema.getAlerts())) {
                    held.put(alert, alertKey(database.getName(), schema.getName(), alert.getName()));
                }
            }
        }
        return held;
    }

    /**
     * Brings the task and alert timers in line with the catalog after a statement that may have dropped, replaced,
     * moved or restored tasks or alerts: a timer whose task or alert the catalog no longer holds where it was armed,
     * or that is no longer started (a task: on that schedule), is cancelled, and while the scheduler runs every
     * started task and alert the catalog holds is armed, one an UNDROP brought back started among them. A task or an
     * alert that keeps its place keeps its timer.
     */
    public void reconcile() {
        if (!running && armedTasks.isEmpty() && armedAlerts.isEmpty()) {
            return;
        }
        reconcileAlerts();
        synchronized (armLock) {
            // Read holding the timers: statements of different databases bring them in line beside each other, and a
            // reading taken before another one dropped a task and cancelled its timer would arm that timer again.
            final Map<Task, String> held = heldTasks();
            for (final Map.Entry<String, ArmedTask> armed : new ArrayList<>(armedTasks.entrySet())) {
                final Task task = armed.getValue().getTask();
                if (!armed.getKey().equals(held.get(task)) || task.getState() != TaskState.STARTED
                        || !armed.getValue().arms(task)) {
                    unscheduleTask(armed.getKey());
                }
            }
            if (running) {
                for (final Map.Entry<Task, String> task : held.entrySet()) {
                    if (task.getKey().getState() == TaskState.STARTED) {
                        scheduleTask(task.getValue(), task.getKey());
                    }
                }
            }
        }
    }

    /** The alert half of {@link #reconcile}. */
    private void reconcileAlerts() {
        synchronized (armLock) {
            final Map<Alert, String> held = heldAlerts();
            for (final Map.Entry<String, Alert> armed : new ArrayList<>(armedAlerts.entrySet())) {
                final Alert alert = armed.getValue();
                if (!armed.getKey().equals(held.get(alert)) || alert.getState() != AlertState.STARTED) {
                    unscheduleTask(armed.getKey());
                }
            }
            if (running) {
                armStartedAlerts();
            }
        }
    }

    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        if (sweep != null) {
            sweep.cancel(false);
            sweep = null;
        }

        // Cancel all scheduled tasks
        for (final ScheduledFuture<?> future : scheduledTasks.values()) {
            future.cancel(false);
        }
        scheduledTasks.clear();
        armedTasks.clear();
        armedAlerts.clear();
        armedRuns.clear();
        cronGenerations.clear();
        for (final Alert alert : heldAlerts().keySet()) {
            alert.setNewDataWatch(null);
        }

        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(10, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (final InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }

        logger.info("Task scheduler stopped");
    }

    public void scheduleTask(final String qualifiedTaskName, final Task task) {
        if (!running) {
            logger.warn("Task scheduler not running, cannot schedule task: {}", qualifiedTaskName);
            return;
        }

        if (task.getState() != TaskState.STARTED) {
            logger.debug("Task {} is not in STARTED state, skipping schedule", qualifiedTaskName);
            return;
        }

        // Skip scheduling for manual-only tasks (no schedule)
        if (task.getSchedule() == null) {
            logger.info("Task {} is manual-only (no schedule), skipping automatic scheduling", qualifiedTaskName);
            return;
        }

        synchronized (armLock) {
            final ArmedTask armed = armedTasks.get(qualifiedTaskName);
            if (armed != null && armed.arms(task) && scheduledTasks.containsKey(qualifiedTaskName)) {
                // RESUME of a task already started: its timer runs on as it was, and no second one is armed.
                return;
            }
            // A timer of another task under this key - one dropped or replaced - or of this task under the key it
            // had before it moved, goes before this one is armed.
            unscheduleTask(qualifiedTaskName);
            disarmTimersOf(task);

            // A CRON schedule names calendar instants, not an interval: see armCron.
            if (task.getScheduleType() == ScheduleType.CRON) {
                armCron(qualifiedTaskName, task);
                if (scheduledTasks.containsKey(qualifiedTaskName)) {
                    armedTasks.put(qualifiedTaskName, new ArmedTask(task, task.getSchedule()));
                }
                return;
            }

            // Parse schedule
            final long delaySeconds = parseSchedule(task.getSchedule(), task.getScheduleType());

            // Schedule the task. The first run happens at the NEXT schedule tick (Snowflake semantics),
            // not immediately on RESUME.
            final ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                armed(qualifiedTaskName, new Runnable() {
                    @Override
                    public void run() {
                        fireScheduled(qualifiedTaskName, task);
                    }
                }),
                delaySeconds,
                delaySeconds,
                TimeUnit.SECONDS
            );

            scheduledTasks.put(qualifiedTaskName, future);
            armedTasks.put(qualifiedTaskName, new ArmedTask(task, task.getSchedule()));
            task.setNextRunTime(Instant.now().plusSeconds(delaySeconds));

            logger.info("Scheduled task: {} with interval: {} seconds", qualifiedTaskName, delaySeconds);
        }
    }

    /**
     * Notes what the timer about to be armed under a key runs, so it can be run without waiting for it, and answers
     * what the timer is given: a run that fails leaves the timer to fire again.
     */
    private Runnable armed(final String key, final Runnable run) {
        final Runnable kept = new PeriodicJob("The scheduled run of " + key, run);
        armedRuns.put(key, kept);
        return kept;
    }

    /**
     * Runs what the timer armed under a key runs when it falls due, now and in the calling thread.
     *
     * @param key the scheduler key of a task or an alert whose timer is armed
     */
    void fallDue(final String key) {
        armedRuns.get(key).run();
    }

    /**
     * Runs what the timer armed under a key runs when it falls due, now and on a thread of the pool, as the timer
     * does.
     *
     * @param key the scheduler key of a task or an alert whose timer is armed
     */
    void fallDueOnPool(final String key) {
        scheduler.execute(armedRuns.get(key));
    }

    /** Cancels every timer armed for this very alert, under whichever key it was armed. */
    private void disarmTimersOf(final Alert alert) {
        synchronized (armLock) {
            for (final Map.Entry<String, Alert> armed : new ArrayList<>(armedAlerts.entrySet())) {
                if (armed.getValue() == alert) {
                    unscheduleTask(armed.getKey());
                }
            }
        }
    }

    /** Cancels every timer armed for this very task, under whichever key it was armed. */
    private void disarmTimersOf(final Task task) {
        synchronized (armLock) {
            for (final Map.Entry<String, ArmedTask> armed : new ArrayList<>(armedTasks.entrySet())) {
                if (armed.getValue().getTask() == task) {
                    unscheduleTask(armed.getKey());
                }
            }
        }
    }

    public void unscheduleTask(final String qualifiedTaskName) {
        final ScheduledFuture<?> future;
        synchronized (armLock) {
            cronGenerations.remove(qualifiedTaskName);
            armedTasks.remove(qualifiedTaskName);
            armedAlerts.remove(qualifiedTaskName);
            armedRuns.remove(qualifiedTaskName);
            future = scheduledTasks.remove(qualifiedTaskName);
        }
        if (future != null) {
            future.cancel(false);
            logger.info("Unscheduled task: {}", qualifiedTaskName);
        }
    }

    /**
     * Arm a CRON task's NEXT calendar fire as a one-shot timer that re-arms itself once its run is
     * over. The schedule names wall-clock instants in its own zone — {@code 30 9 * * 1-5
     * America/Los_Angeles} is 09:30 on weekdays there — which no fixed rate counted from RESUME can
     * express. Computing the next fire only after a run finishes also gives NO_OVERLAP for free: a
     * fire that falls due while the previous run is still going is skipped, not queued.
     */
    private void armCron(final String qualifiedTaskName, final Task task) {
        final CronSchedule cron;
        try {
            cron = CronSchedule.parse(task.getSchedule());
        } catch (final RuntimeException unusable) {
            logger.warn("Task {} has an unusable CRON schedule '{}' — not armed", qualifiedTaskName,
                task.getSchedule());
            return;
        }
        final ZonedDateTime now = ZonedDateTime.now(cron.zone());
        final ZonedDateTime next = cron.nextFireAfter(now);
        if (next == null) {
            logger.warn("Task {} CRON schedule '{}' names no future instant — not armed", qualifiedTaskName,
                task.getSchedule());
            return;
        }
        synchronized (armLock) {
            if (!running || task.getState() != TaskState.STARTED) {
                return;
            }
            final long generation = ++lastGeneration;
            cronGenerations.put(qualifiedTaskName, generation);
            final Runnable fire = new Runnable() {
                @Override
                public void run() {
                    try {
                        fireScheduled(qualifiedTaskName, task);
                    } finally {
                        rearmCron(qualifiedTaskName, task, generation);
                    }
                }
            };
            final ScheduledFuture<?> future = scheduler.schedule(armed(qualifiedTaskName, fire), Math.max(0L, Duration.between(now, next).toMillis()), TimeUnit.MILLISECONDS);
            scheduledTasks.put(qualifiedTaskName, future);
            task.setNextRunTime(next.toInstant());
        }
        logger.info("Scheduled task: {} for {} ({})", qualifiedTaskName, next, task.getSchedule());
    }

    /** Re-arm a CRON task after its run, unless a SUSPEND or a later RESUME retired this timer. */
    private void rearmCron(final String qualifiedTaskName, final Task task, final long generation) {
        synchronized (armLock) {
            final Long current = cronGenerations.get(qualifiedTaskName);
            if (current == null || current.longValue() != generation) {
                return;
            }
            armCron(qualifiedTaskName, task);
        }
    }

    /** The scheduler key of an alert: its qualified name, kept apart from the task keys. */
    public static String alertKey(final String databaseName, final String schemaName, final String alertName) {
        return "ALERT " + QualifiedName.key(databaseName, schemaName, alertName);
    }

    /** Arm every STARTED alert in the catalog that is not already scheduled where it is. */
    private void armStartedAlerts() {
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final Alert alert : new ArrayList<>(schema.getAlerts())) {
                    if (alert.getState() == AlertState.STARTED) {
                        // An armed alert keeps its timer: armAlert stacks no second one.
                        armAlert(database.getName(), schema.getName(), alert);
                    }
                }
            }
        }
    }

    /**
     * ALTER ALERT … RESUME: the alert is started and its schedule armed, the first evaluation falling due one
     * interval (or at the next CRON instant) after the resume. Starts the scheduler when it is not running. A resumed
     * alert shows was_auto_suspended false from then on, until the account suspends it again (live-verified).
     */
    public void resumeAlert(final String databaseName, final String schemaName, final Alert alert) {
        if (!recovering) {
            start();
        }
        alert.setState(AlertState.STARTED);
        alert.setWasAutoSuspended(Boolean.FALSE);
        if (running) {
            armAlert(databaseName, schemaName, alert);
        }
    }

    /** ALTER ALERT … SUSPEND, or a dropped alert: the alert's schedule is disarmed. */
    public void suspendAlert(final String databaseName, final String schemaName, final Alert alert) {
        alert.setState(AlertState.SUSPENDED);
        alert.setNextScheduledTime(null);
        alert.setNewDataWatch(null);
        unscheduleTask(alertKey(databaseName, schemaName, alert.getName()));
    }

    /** Re-arms a started alert whose schedule changed. */
    public void rescheduleAlert(final String databaseName, final String schemaName, final Alert alert) {
        unscheduleTask(alertKey(databaseName, schemaName, alert.getName()));
        armAlert(databaseName, schemaName, alert);
    }

    /** EXECUTE ALERT: the alert is evaluated now, in the calling thread, whatever its state. */
    public AlertExecution executeAlertNow(final String databaseName, final String schemaName, final Alert alert) {
        if (taskExecutor.ranAlready()) {
            return null;
        }
        return new AlertRunner(catalog, taskExecutor).run(databaseName, schemaName, alert, "EXECUTE ALERT");
    }

    /**
     * Arms a started alert's schedule: an interval schedule fires every {@code n} minutes from now, a CRON one
     * at its next calendar instant and then re-arms after each evaluation. An evaluation that falls due while
     * the previous one still runs is skipped. An alert on new data, one without a schedule, starts watching its
     * table or view instead (see {@link #sweepNewDataAlerts}).
     */
    private void armAlert(final String databaseName, final String schemaName, final Alert alert) {
        if (!running || alert.getState() != AlertState.STARTED) {
            return;
        }
        if (alert.getSchedule() == null) {
            // The rows a replay of the write-ahead log writes again are not new: the alert watches once it is over.
            if (alert.getNewDataWatch() == null && !StatementClock.isReplay()) {
                watchNewData(databaseName, schemaName, alert, false);
            }
            return;
        }
        final String key = alertKey(databaseName, schemaName, alert.getName());
        synchronized (armLock) {
            if (armedAlerts.get(key) == alert && scheduledTasks.containsKey(key)) {
                // RESUME of an alert already started: its timer runs on as it was, and no second one is armed.
                return;
            }
            // A timer of another alert under this key - one dropped or replaced - or of this alert under the key it
            // had before it moved, goes before this one is armed.
            unscheduleTask(key);
            disarmTimersOf(alert);
        }
        final Runnable evaluation = new Runnable() {
            @Override
            public void run() {
                if (alert.getState() != AlertState.STARTED || !runningTasks.add(key)) {
                    return;
                }
                try {
                    evaluateScheduled(key, databaseName, schemaName, alert);
                } catch (final RuntimeException failure) {
                    logger.error("Alert {} evaluation failed: {}", key, failure.getMessage());
                } finally {
                    runningTasks.remove(key);
                }
                if (alert.getState() != AlertState.STARTED) {
                    disarmTimersOf(alert);
                }
            }
        };
        if (alert.getSchedule().toUpperCase(Locale.ROOT).contains("CRON")) {
            armAlertCron(key, alert, evaluation);
            synchronized (armLock) {
                if (scheduledTasks.containsKey(key)) {
                    armedAlerts.put(key, alert);
                }
            }
            return;
        }
        final long seconds = AlertRunner.seconds(alert.getSchedule());
        synchronized (armLock) {
            scheduledTasks.put(key, scheduler.scheduleAtFixedRate(armed(key, evaluation), seconds, seconds, TimeUnit.SECONDS));
            armedAlerts.put(key, alert);
        }
        alert.setNextScheduledTime(Instant.now().plusSeconds(seconds));
    }

    private void armAlertCron(final String key, final Alert alert, final Runnable evaluation) {
        final CronSchedule cron;
        try {
            cron = CronSchedule.parse(alert.getSchedule());
        } catch (final RuntimeException unusable) {
            logger.warn("Alert {} has an unusable CRON schedule '{}' — not armed", key, alert.getSchedule());
            return;
        }
        final ZonedDateTime now = ZonedDateTime.now(cron.zone());
        final ZonedDateTime next = cron.nextFireAfter(now);
        if (next == null) {
            return;
        }
        synchronized (armLock) {
            if (!running || alert.getState() != AlertState.STARTED) {
                return;
            }
            final long generation = ++lastGeneration;
            cronGenerations.put(key, generation);
            scheduledTasks.put(key, scheduler.schedule(armed(key, new Runnable() {
                @Override
                public void run() {
                    try {
                        evaluation.run();
                    } finally {
                        synchronized (armLock) {
                            final Long current = cronGenerations.get(key);
                            if (current != null && current.longValue() == generation) {
                                armAlertCron(key, alert, evaluation);
                            }
                        }
                    }
                }
            }), Math.max(0L, Duration.between(now, next).toMillis()), TimeUnit.MILLISECONDS));
            alert.setNextScheduledTime(next.toInstant());
        }
    }

    public void resumeTask(final String qualifiedTaskName, final Task task) {
        // Lazy-start: ALTER TASK … RESUME arms the schedule without requiring the embedder to have
        // called startTaskScheduler() first (Snowflake semantics — RESUME is what activates a task).
        if (!recovering) {
            start();
        }
        task.setState(TaskState.STARTED);
        task.setResumedBy(taskExecutor.currentUser());
        if (running) {
            scheduleTask(qualifiedTaskName, task);
        }
    }

    public void suspendTask(final String qualifiedTaskName, final Task task) {
        task.setState(TaskState.SUSPENDED);
        unscheduleTask(qualifiedTaskName);
        disarmTimersOf(task);
    }

    /**
     * An alert's timer fired: the alert is evaluated while it is the alert the catalog holds where the timer was
     * armed. A timer of an alert since dropped or replaced - the alert itself, or the schema or the database it was
     * in - evaluates nothing, and is cancelled.
     *
     * @param key          the key the timer was armed under
     * @param databaseName the alert's database
     * @param schemaName   the alert's schema
     * @param alert        the alert the timer was armed for
     */
    void evaluateScheduled(final String key, final String databaseName, final String schemaName, final Alert alert) {
        taskExecutor.runScheduled(new Runnable() {
            @Override
            public void run() {
                // Judged holding the engine, so no statement drops the alert between the look and the evaluation.
                if (!key.equals(heldAlerts().get(alert))) {
                    logger.info("Alert {} is no longer an alert of the catalog — its timer is cancelled", key);
                    disarmTimersOf(alert);
                    return;
                }
                new AlertRunner(catalog, taskExecutor).run(databaseName, schemaName, alert, "SCHEDULE");
            }
        });
    }

    /**
     * A task's timer fired: the task runs, where the catalog holds it now, while it is the started task the catalog
     * holds. A timer of a task since dropped or replaced - the task itself, or the schema or the database it was
     * in - or suspended runs nothing, and is cancelled.
     *
     * @param qualifiedTaskName the key the timer was armed under
     * @param task              the task the timer was armed for
     */
    void fireScheduled(final String qualifiedTaskName, final Task task) {
        taskExecutor.runScheduled(new Runnable() {
            @Override
            public void run() {
                // Judged holding the engine, so no statement drops the task between the look and the run.
                final String home = heldTasks().get(task);
                if (home == null || task.getState() != TaskState.STARTED) {
                    logger.info("Task {} is no longer a started task of the catalog — its timer is cancelled",
                        qualifiedTaskName);
                    disarmTimersOf(task);
                    return;
                }
                executeTask(home, task);
            }
        });
    }

    private void executeTask(final String qualifiedTaskName, final Task task) {
        // A scheduled run is scheduled by whoever resumed the task (live-verified).
        SCHEDULED_BY.set(task.getResumedBy());
        try {
            runGraph(qualifiedTaskName, task, TaskTrigger.SCHEDULE, task.getConfig());
        } finally {
            SCHEDULED_BY.remove();
        }
    }

    /**
     * One run of the graph a root task starts: the root, the resumed tasks after it, and once they are done
     * the root's finalizer task when it is resumed — whether the graph succeeded or failed, but not when the
     * root's condition skipped the run. Every task of the run reads the one configuration.
     *
     * @param rootKey the root's scheduler key
     * @param root    the root task
     * @param trigger what started the run
     * @param config  the run's configuration, or null
     */
    private void runGraph(final String rootKey, final Task root, final TaskTrigger trigger, final String config) {
        final String prior = CURRENT_GRAPH_CONFIG.get();
        CURRENT_GRAPH_CONFIG.set(config);
        try {
            final int runsBefore = root.getExecutionHistory().size();
            final GraphRun run = new GraphRun();
            executeTask(rootKey, root, run, trigger);
            if (root.getExecutionHistory().size() <= runsBefore || TaskGraphs.skipped(lastRun(root))) {
                // No graph run began: the run overlapped one still going, or the root's condition skipped it.
                return;
            }
            final TaskExecution began = root.getExecutionHistory().get(runsBefore);
            final Schema schema = schemaOfKey(rootKey);
            // TASK_AUTO_RETRY_ATTEMPTS, the root's: a graph run that failed runs again from the task runs of it that
            // failed, each retry its next attempt (documented).
            for (int retry = 0; schema != null && retry < root.getTaskAutoRetryAttempts()
                    && graphRunFailed(schema, root, began); retry++) {
                retryGraphRun(rootKey, root, schema, began, null, TaskTrigger.AUTOMATIC_RETRY, config);
            }
            final int attempt = schema == null ? 1
                : TaskGraphs.lastAttempt(schema, root, began.getStartInstant(), null);
            if (attempt > 1) {
                CURRENT_ATTEMPT.set(Integer.valueOf(attempt));
            }
            try {
                runFinalizer(rootKey, root, run, trigger);
            } finally {
                CURRENT_ATTEMPT.remove();
            }
            if (schema != null) {
                countFailures(rootKey, root, schema, began);
            }
        } finally {
            if (prior == null) {
                CURRENT_GRAPH_CONFIG.remove();
            } else {
                CURRENT_GRAPH_CONFIG.set(prior);
            }
        }
    }

    /**
     * Whether a graph run failed: a task of it, the root, a child or the finalizer, whose last run in it failed.
     *
     * @param began the root's run that began the graph run
     */
    private static boolean graphRunFailed(final Schema schema, final Task root, final TaskExecution began) {
        final List<Task> tasks = new ArrayList<>();
        tasks.add(root);
        tasks.addAll(TaskGraphs.descendants(schema, root, true));
        for (final Task task : tasks) {
            final TaskExecution last = TaskGraphs.lastRunWithin(task, began.getStartInstant(), null, 0);
            if (last != null && TaskExecutionState.FAILED.name().equals(last.getState())) {
                return true;
            }
        }
        return false;
    }

    /**
     * SUSPEND_TASK_AFTER_NUM_FAILURES, the root's: the root is suspended once that many of its graph runs in a row
     * failed, retries included, a failure of any task of the graph counted; a graph run that succeeds counts afresh
     * (documented).
     */
    private void countFailures(final String rootKey, final Task root, final Schema schema, final TaskExecution began) {
        if (!graphRunFailed(schema, root, began)) {
            if (root.getFailureCount() > 0) {
                root.resetFailedGraphRuns();
                tell(rootKey, root, null, false);
            }
            return;
        }
        boolean suspended = false;
        final int failures = root.countFailedGraphRun();
        if (root.getSuspendTaskAfterNumFailures() > 0 && failures >= root.getSuspendTaskAfterNumFailures()) {
            logger.warn("Task {} reached {} failed graph runs in a row — suspending", rootKey, failures);
            // The root's own failed run that suspends a started root is listed as the one that did.
            final TaskExecution last = TaskGraphs.lastRunWithin(root, began.getStartInstant(), null, 0);
            if (root.isActive() && last != null && TaskExecutionState.FAILED.name().equals(last.getState())) {
                last.suspending(true);
                suspended = true;
            }
            suspendTask(rootKey, root);
        }
        tell(rootKey, root, null, suspended);
    }

    /** The schema a scheduler key's task is in, or null when the key names no schema there is. */
    private Schema schemaOfKey(final String key) {
        final String[] parts = QualifiedName.parse(key).parts();
        if (parts.length != 3) {
            return null;
        }
        final Database database = catalog.getDatabase(parts[0]);
        return database == null ? null : database.getSchema(parts[1]);
    }

    /** A task's latest recorded run. */
    private static TaskExecution lastRun(final Task task) {
        final List<TaskExecution> history = task.getExecutionHistory();
        return history.get(history.size() - 1);
    }

    /** Run the resumed finalizer task of a root, after the rest of its graph run. */
    private void runFinalizer(final String rootKey, final Task root, final GraphRun run,
                              final TaskTrigger trigger) {
        final Schema schema = schemaOfKey(rootKey);
        final Task finalizer = schema == null ? null : TaskGraphs.finalizerOf(schema, root);
        if (finalizer != null && finalizer.getState() == TaskState.STARTED) {
            final String[] parts = QualifiedName.parse(rootKey).parts();
            executeTask(schedulerKey(parts[0], parts[1], finalizer.getName()), finalizer, run, trigger);
        }
    }

    private void executeTask(final String qualifiedTaskName, final Task task, final GraphRun run,
                             final TaskTrigger trigger) {
        // Each task runs at most once per DAG run; the set also guards against dependency cycles.
        if (!run.enter(task)) {
            return;
        }
        // ALLOW_OVERLAPPING_EXECUTION = FALSE (the default): a run that would overlap an in-flight
        // run of the same task is skipped rather than executed concurrently.
        final boolean overlapGuard = !task.isAllowOverlappingExecution();
        if (overlapGuard && !runningTasks.add(qualifiedTaskName)) {
            logger.debug("Task {} is already running and overlapping execution is not allowed — skipping",
                qualifiedTaskName);
            return;
        }
        try {
            runTaskOnce(qualifiedTaskName, task, run, trigger);
        } finally {
            if (overlapGuard) {
                runningTasks.remove(qualifiedTaskName);
            }
        }
    }

    private void runTaskOnce(final String qualifiedTaskName, final Task task, final GraphRun run,
                             final TaskTrigger trigger) {
        // Run the whole task (WHEN condition, body, DAG cascade) with its HOME database/schema bound to
        // this thread only. The scheduler fires on its own thread against the shared engine: resolving
        // and save/restoring context through the global fields raced the interactive thread — a slow
        // task's unwind restored a stale (possibly meanwhile-dropped) database over whatever that
        // thread had switched to, and the task body itself resolved unqualified names against the
        // interactive session's database instead of its own. Nested scopes (DAG children) restore the
        // parent's scope on exit.
        final String[] nameParts = QualifiedName.parse(qualifiedTaskName).parts();
        final String taskDatabase = nameParts.length == 3 ? nameParts[0] : catalog.getCurrentDatabase();
        final String taskSchema = nameParts.length >= 2 ? nameParts[nameParts.length - 2] : catalog.getCurrentSchema();
        final String[] priorScope = catalog.currentSessionScope();
        catalog.beginSessionScope(taskDatabase, taskSchema);
        try {
            // A run is a session of its own, whether the schedule or an EXECUTE TASK started it: it never joins
            // the caller's transaction or history (see TaskExecutor#runInOwnSession). Each DAG child the run
            // cascades to opens its own in turn.
            // The run acts with the role that owns the task, whoever started it (see TaskExecutor#runAsOwner).
            taskExecutor.runAsOwner(new Runnable() {
                @Override
                public void run() {
                    runTaskOnceInScope(qualifiedTaskName, task, run, trigger);
                }
            }, task.getSessionParameters(), task.getOwner());
        } finally {
            catalog.restoreSessionScope(priorScope);
        }
    }

    /** Records a task's run in its history, and tells what keeps it across a restart. */
    private void record(final String key, final Task task, final TaskExecution run) {
        task.recordExecution(run);
        tell(key, task, run, false);
    }

    /**
     * Tells what keeps the tasks across a restart of a run, or of a change of a task's state: under the key the
     * catalog holds the task by now, which its own statements may have moved it from. One it no longer holds is no
     * task a restart brings back.
     */
    private void tell(final String key, final Task task, final TaskExecution run, final boolean suspended) {
        final Schema schema = schemaOrNull(key);
        final boolean stands = schema != null
            && schema.getTasks().contains(task) && QualifiedName.parse(key).last().equals(task.getName());
        final String held = stands ? key : heldTasks().get(task);
        if (held != null) {
            taskExecutor.taskRan(held, task, run, suspended);
        }
    }

    /** {@link #schemaOfKey}, or null where the database or the schema is gone. */
    private Schema schemaOrNull(final String key) {
        try {
            return schemaOfKey(key);
        } catch (final RuntimeException gone) {
            return null;
        }
    }

    /** A run's stamp: an instant at the account's millisecond resolution. */
    private static Instant stamp(final Instant instant) {
        return instant.truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * A run with the query that ran the task's statement — its id and the code of the error it failed with, as the
     * query's history row has them, the code in six digits ({@code 000627}) — and the user the run was scheduled by
     * (live-verified).
     */
    private TaskExecution ranAs(final Task task, final TaskExecution run) {
        final QueryHistory ran = taskExecutor.lastRecordedQuery();
        final boolean ours = ran != null && task.getSqlStatement() != null
            && QueryHistory.listed(task.getSqlStatement()).equals(ran.getQueryText());
        return run.returning(task.getLastReturnValue()).configured(CURRENT_GRAPH_CONFIG.get())
            .ranAs(ours ? ran.getQueryId() : null, ours && ran.getErrorCode() != null
            ? String.format(Locale.ROOT, "%06d", ran.getErrorCode()) : null, SCHEDULED_BY.get());
    }

    /**
     * A run its WHEN condition skipped: it began, and is listed SKIPPED with no query, but its statement did not run
     * (documented); its error is the condition's, 0040003 "Conditional expression for task evaluated to false.". It
     * counts neither as a success nor as a failure.
     */
    private TaskExecution skipped(final Instant scheduledTime, final TaskTrigger trigger) {
        final Integer retried = CURRENT_ATTEMPT.get();
        return new TaskExecution(scheduledTime, scheduledTime, stamp(Instant.now()), TaskExecutionState.SKIPPED,
            "Conditional expression for task evaluated to false.", 0, trigger,
            retried == null ? 1 : retried.intValue()).ranAs(null, "0040003", SCHEDULED_BY.get());
    }

    /**
     * A run whose WHEN condition could not be evaluated: it began, and is listed FAILED with no query, the error
     * the condition's own with its code in six digits ({@code 001046} for a stream that is not there); its
     * statement did not run.
     */
    private TaskExecution conditionFailed(final Instant scheduledTime, final TaskTrigger trigger,
                                          final Exception failure) {
        final Integer retried = CURRENT_ATTEMPT.get();
        return new TaskExecution(scheduledTime, scheduledTime, stamp(Instant.now()), TaskExecutionState.FAILED,
            failure.getMessage(), 0, trigger, retried == null ? 1 : retried.intValue())
            .configured(CURRENT_GRAPH_CONFIG.get())
            .ranAs(null, String.format(Locale.ROOT, "%06d", FailureCode.of(failure).code()), SCHEDULED_BY.get());
    }

    private void runTaskOnceInScope(final String qualifiedTaskName, final Task task, final GraphRun run,
                                    final TaskTrigger trigger) {
        // Read the way SQL reads the time, so what the run does next reads a later instant.
        final Instant scheduledTime = stamp(StatementClock.observed());
        logger.info("Executing task: {}", qualifiedTaskName);
        // (Predecessor gating is implemented by the cascade itself: a child runs only via
        // runDependentTasks once every predecessor has succeeded in this graph run (see GraphRun).
        // USER_TASK_TIMEOUT_MS is NOT enforced — the engine has no statement-cancellation mechanism.)

        // Evaluate WHEN condition — skip execution if condition is false
        if (task.getCondition() != null && !task.getCondition().isEmpty()) {
            try {
                final List<ResultSet> condResult =
                    taskExecutor.evaluateCondition("SELECT (" + task.getCondition() + ")");
                if (!condResult.isEmpty() && !condResult.get(0).getRows().isEmpty()) {
                    final Object condVal = condResult.get(0).getRows().get(0).getValue(0);
                    final boolean condMet = condVal instanceof Boolean ? (Boolean) condVal
                        : condVal != null && !"false".equalsIgnoreCase(condVal.toString())
                            && !"0".equals(condVal.toString());
                    if (!condMet) {
                        logger.debug("Task {} WHEN condition evaluated to false, skipping", qualifiedTaskName);
                        record(qualifiedTaskName, task, skipped(scheduledTime, trigger));
                        return;
                    }
                }
            } catch (final Exception e) {
                // A WHEN condition that cannot be evaluated (e.g. references a dropped object) fails the
                // run — it must not fall through and execute the body unconditionally.
                logger.warn("Failed to evaluate WHEN condition for task {} — the run fails: {}",
                    qualifiedTaskName, e.getMessage());
                record(qualifiedTaskName, task, conditionFailed(scheduledTime, trigger, e));
                return;
            }
        }

        // Execute the body once, recorded in the task history as the attempt of its graph run this is. A failure is
        // retried, and counted toward the root's suspension, for the graph run as a whole (see runGraph).
        CURRENT_TASK.set(task);
        CURRENT_KEY.set(qualifiedTaskName);
        final Integer retried = CURRENT_ATTEMPT.get();
        final int graphAttempt = retried == null ? 1 : retried.intValue();
        try {
            // The run reads a time of its own. Under EXECUTE TASK the caller's statement instant moves on, so the
            // body's CURRENT_TIMESTAMP is the start recorded here. On the scheduler's thread the body pins a later
            // instant than this reading.
            StatementClock.advance();
            final Instant startTime = stamp(StatementClock.observed());
            // Until it ends the run is listed EXECUTING, while it waits for a held table too (live-verified).
            final TaskExecution running = new TaskExecution(scheduledTime, startTime, null,
                TaskExecutionState.EXECUTING, null, 0, trigger, graphAttempt).ranAs(null, null, SCHEDULED_BY.get());
            task.beginRun(running);
            task.setLastReturnValue(null);
            try {
                final int rowsAffected = taskExecutor.execute(task.getSqlStatement());

                record(qualifiedTaskName, task, ranAs(task, new TaskExecution(scheduledTime, startTime, stamp(Instant.now()),
                    TaskExecutionState.SUCCEEDED, null, rowsAffected, trigger, graphAttempt)));

                // Calculate next run time (only for interval-scheduled tasks — a CRON task
                // stamps its next fire when it re-arms)
                if (task.getSchedule() != null && task.getScheduleType() != ScheduleType.CRON) {
                    final long delaySeconds = parseSchedule(task.getSchedule(), task.getScheduleType());
                    task.setNextRunTime(Instant.now().plusSeconds(delaySeconds));
                }

                logger.info("Task {} completed successfully. Rows affected: {}", qualifiedTaskName, rowsAffected);

                // Run dependent (AFTER this-task) tasks: a DAG child executes once every predecessor has
                // completed successfully in this graph run, provided the child is resumed (STARTED). A
                // skipped (WHEN false) or failed parent does not cascade.
                run.succeeded(task);
                runDependentTasks(qualifiedTaskName, task, run, trigger);
            } catch (final Exception e) {
                record(qualifiedTaskName, task, ranAs(task, new TaskExecution(scheduledTime, startTime, stamp(Instant.now()),
                    TaskExecutionState.FAILED, e.getMessage(), 0, trigger, graphAttempt)));
                logger.error("Task {} failed (attempt {}): {}", qualifiedTaskName, graphAttempt, e.getMessage());
            } finally {
                task.endRun(running);
            }
        } finally {
            CURRENT_TASK.remove();
            CURRENT_KEY.remove();
        }
    }

    /** An interval schedule's length in seconds ({@code 90 SECONDS}, {@code 1 HOUR}); an hour when it is none. */
    private long parseSchedule(final String schedule, final ScheduleType scheduleType) {
        if (scheduleType == ScheduleType.MINUTES) {
            final long seconds = IntervalSchedule.seconds(schedule);
            if (seconds > 0L) {
                return seconds;
            }
            logger.warn("Invalid schedule format: {}, defaulting to 60 minutes", schedule);
        }
        return 3600L;
    }

    /**
     * Execute every resumed task of the parent's own schema that lists {@code parent} as an AFTER predecessor and whose
     * predecessors have all succeeded in this graph run (see GraphRun). A graph lives in one schema (documented: "All
     * tasks in a task graph must exist in the same schema"), so a task of another schema that follows a task of the
     * same name is no part of the run. A child waiting on another predecessor runs when that one succeeds, and not at
     * all when it fails.
     *
     * @param parentKey the parent's scheduler key, which names its database and schema
     */
    private void runDependentTasks(final String parentKey, final Task parent, final GraphRun run,
                                   final TaskTrigger trigger) {
        final String[] parts = QualifiedName.parse(parentKey).parts();
        if (parts.length != 3) {
            return;
        }
        final Database database = catalog.getDatabase(parts[0]);
        final Schema schema = database == null ? null : database.getSchema(parts[1]);
        if (schema == null) {
            return;
        }
        for (final Task candidate : new ArrayList<>(schema.getTasks())) {
            // Only resumed children run, each once every predecessor has succeeded.
            if (candidate.getState() == TaskState.STARTED && GraphRun.follows(candidate, parent)
                    && run.ready(candidate)) {
                executeTask(schedulerKey(parts[0], parts[1], candidate.getName()), candidate, run, trigger);
            }
        }
    }

    /**
     * Execute a task immediately (for testing)
     */
    public void executeTaskNow(final String qualifiedTaskName, final Task task) {
        taskExecutor.runScheduled(new Runnable() {
            @Override
            public void run() {
                executeTask(qualifiedTaskName, task);
            }
        });
    }

    /**
     * Execute a task manually by name (for EXECUTE TASK command)
     */
    public void executeTaskManually(final String qualifiedTaskName) {
        executeTaskManually(qualifiedTaskName, false);
    }

    /**
     * Execute a root task manually by name: EXECUTE TASK, or with {@code retryLast} EXECUTE TASK … RETRY LAST,
     * which starts a new graph run at the task runs that failed in the root task's last graph run.
     */
    public void executeTaskManually(final String qualifiedTaskName, final boolean retryLast) {
        executeTaskManually(qualifiedTaskName, retryLast, null, null);
    }

    /**
     * Execute a root task manually by name: EXECUTE TASK, optionally {@code USING CONFIG} a configuration merged
     * over the task's own for this run alone; with {@code retryLast} EXECUTE TASK … RETRY LAST, and with a
     * group id EXECUTE TASK … RETRY GRAPH RUN GROUP, each starting a new graph run at the task runs that failed
     * in that graph run.
     *
     * @param qualifiedTaskName  the task as named
     * @param retryLast          whether to retry the last graph run
     * @param retryGraphRunGroup the GRAPH_RUN_GROUP_ID of the graph run to retry, or null
     * @param usingConfig        the run's configuration, or null
     */
    public void executeTaskManually(final String qualifiedTaskName, final boolean retryLast,
                                    final String retryGraphRunGroup, final String usingConfig) {
        if (taskExecutor.ranAlready()) {
            return;
        }
        // A run EXECUTE TASK starts is scheduled by the user who ran the statement (live-verified).
        SCHEDULED_BY.set(taskExecutor.currentUser());
        try {
            executeManually(qualifiedTaskName, retryLast, retryGraphRunGroup, usingConfig);
        } finally {
            SCHEDULED_BY.remove();
        }
    }

    private void executeManually(final String qualifiedTaskName, final boolean retryLast,
                                 final String retryGraphRunGroup, final String usingConfig) {
        // The task's schema as every object's is resolved (see Catalog.requireOwningSchema): a fully qualified
        // name's database is honoured, so a task in another database runs from wherever the session is
        // (live-verified), and the task is named exactly - a quoted name in another case is another task.
        final Schema schema = catalog.requireOwningSchema(QualifiedName.parse(qualifiedTaskName));
        final Database db = catalog.databaseExact(schema.getDatabaseName());
        final Task task = schema.getTaskExact(QualifiedName.parse(qualifiedTaskName).last());

        // ★ ONLY A ROOT RUNS ON DEMAND. A task with an AFTER list is refused whether it is resumed or
        // suspended — its graph runs from the root, which cascades to the resumed children. The
        // sentence carries no compilation prefix and names the task fully qualified (live-verified).
        final String key = schedulerKey(db.getName(), schema.getName(), task.getName());
        if (!task.getPredecessors().isEmpty() || task.isFinalizer()) {
            throw new RuntimeException("Execute task cannot be called on non-root task " + key
                + ". Call EXECUTE TASK on the root task of its graph instead.");
        }
        // The configuration is weighed once the task is known to be a root (live-verified order).
        if (usingConfig != null) {
            TaskGraphConfig.requireObject(usingConfig);
        }
        TriggeredTaskInterval.require(task, key);

        if (retryLast) {
            retryLastGraphRun(key, task, schema);
            return;
        }
        if (retryGraphRunGroup != null) {
            retryGraphRunGroup(key, task, schema, retryGraphRunGroup);
            return;
        }
        // Run under the canonical key: the run binds the task's HOME database whatever the session's
        // current one is, and shares the overlap guard with the scheduled runs of the same task.
        runGraph(key, task, TaskTrigger.EXECUTE_TASK, TaskGraphConfig.merge(task.getConfig(), usingConfig));
    }

    /**
     * RETRY GRAPH RUN GROUP: the graph run of the root with that GRAPH_RUN_GROUP_ID runs again from the task
     * runs of it that failed, as RETRY LAST does for the latest one.
     *
     * @throws RuntimeException when no graph run of the root has that id, or when it has no failed task run
     */
    private void retryGraphRunGroup(final String rootKey, final Task root, final Schema schema, final String group) {
        final List<TaskExecution> graphRuns = TaskGraphs.graphRuns(root);
        for (int i = graphRuns.size() - 1; i >= 0; i--) {
            final TaskExecution run = graphRuns.get(i);
            if (group.equals(TaskGraphs.graphRunGroupId(root, TaskGraphs.runId(run.getScheduledInstant())))) {
                final Instant until = i + 1 < graphRuns.size() ? graphRuns.get(i + 1).getStartInstant() : null;
                retryGraphRun(rootKey, root, schema, run, until, TaskTrigger.MANUAL_RETRY, root.getConfig());
                return;
            }
        }
        throw new RuntimeException("Cannot perform retry: Graph run group with ID " + group + " not found.");
    }

    /**
     * RETRY LAST: the latest graph run runs again from its failures, as one more attempt of it.
     *
     * @throws RuntimeException when the root never ran, or when the graph run's last attempt failed nowhere
     */
    private void retryLastGraphRun(final String rootKey, final Task root, final Schema schema) {
        final List<TaskExecution> graphRuns = TaskGraphs.graphRuns(root);
        if (graphRuns.isEmpty()) {
            throw new RuntimeException("Cannot perform retry: no suitable run of graph with root task " + root.getName()
                + " to retry.");
        }
        retryGraphRun(rootKey, root, schema, graphRuns.get(graphRuns.size() - 1), null, TaskTrigger.MANUAL_RETRY,
            root.getConfig());
    }

    /**
     * Run one graph run again from its failures, as its next attempt: the whole graph when the root's last run in
     * it failed, otherwise every task of the graph whose last run in it failed, cascading to its dependents. Each
     * run of the retry belongs to the attempt after the last one the graph run reached (live-verified).
     *
     * @param graphRun the root's run that began the graph run
     * @param until    when the next graph run began, or null for the latest one
     * @param trigger  what started the retry: RETRY LAST or RETRY GRAPH RUN GROUP, or TASK_AUTO_RETRY_ATTEMPTS
     * @param config   the configuration the retry's runs read
     */
    private void retryGraphRun(final String rootKey, final Task root, final Schema schema,
                               final TaskExecution graphRun, final Instant until, final TaskTrigger trigger,
                               final String config) {
        final Instant graphStart = graphRun.getStartInstant();
        final int lastAttempt = TaskGraphs.lastAttempt(schema, root, graphStart, until);
        final String prior = CURRENT_GRAPH_CONFIG.get();
        CURRENT_GRAPH_CONFIG.set(config);
        CURRENT_ATTEMPT.set(Integer.valueOf(lastAttempt + 1));
        try {
            final TaskExecution rootRun = TaskGraphs.lastRunWithin(root, graphStart, until, 0);
            if (rootRun != null && TaskExecutionState.FAILED.name().equals(rootRun.getState())) {
                executeTask(rootKey, root, new GraphRun(), trigger);
                return;
            }
            final List<Task> failed = new ArrayList<>();
            for (final Task candidate : TaskGraphs.descendants(schema, root, true)) {
                final TaskExecution last = TaskGraphs.lastRunWithin(candidate, graphStart, until, 0);
                if (last != null && TaskExecutionState.FAILED.name().equals(last.getState())) {
                    failed.add(candidate);
                }
            }
            if (failed.isEmpty()) {
                throw new RuntimeException(noFailures(root, graphRun, lastAttempt));
            }
            // What succeeded in the graph run stays done: a retried task's children run once its other
            // predecessors are among them.
            final GraphRun run = new GraphRun();
            if (rootRun != null && TaskExecutionState.SUCCEEDED.name().equals(rootRun.getState())) {
                run.succeeded(root);
            }
            for (final Task candidate : TaskGraphs.descendants(schema, root, true)) {
                final TaskExecution last = TaskGraphs.lastRunWithin(candidate, graphStart, until, 0);
                if (last != null && TaskExecutionState.SUCCEEDED.name().equals(last.getState())) {
                    run.succeeded(candidate);
                }
            }
            for (final Task task : failed) {
                executeTask(schedulerKey(schema.getDatabaseName(), schema.getName(), task.getName()), task, run,
                    trigger);
            }
        } finally {
            CURRENT_ATTEMPT.remove();
            if (prior == null) {
                CURRENT_GRAPH_CONFIG.remove();
            } else {
                CURRENT_GRAPH_CONFIG.set(prior);
            }
        }
    }

    /**
     * The refusal of a retry whose graph run's last attempt failed nowhere, naming the run and the attempt as the
     * graph functions do.
     */
    private static String noFailures(final Task root, final TaskExecution graphRun, final int lastAttempt) {
        final Long runId = TaskGraphs.runId(graphRun.getScheduledInstant());
        return "Cannot perform retry: run (GRAPH_RUN_GROUP_ID = " + GraphRunGroup.id(root.getId(), runId)
            + ", attempt = " + lastAttempt + ") of graph with root task " + root.getName() + " had no failures.";
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * How many timers of this scheduler's pool are pending: every armed schedule of a task or an alert, and the
     * dynamic-table sweep while the scheduler runs. A cancelled timer no longer counts.
     */
    public int pendingTimerCount() {
        if (!(scheduler instanceof ThreadPoolExecutor)) {
            return 0;
        }
        int pending = 0;
        for (final Runnable queued : ((ThreadPoolExecutor) scheduler).getQueue().toArray(new Runnable[0])) {
            if (!(queued instanceof Future) || !((Future<?>) queued).isDone()) {
                pending++;
            }
        }
        return pending;
    }

    /**
     * Whether this task currently holds a live timer entry. The key must be built with
     * {@link #schedulerKey}; anything else answers false because it is not the key the scheduler
     * armed under.
     */
    public boolean isScheduled(final String qualifiedTaskName) {
        return scheduledTasks.containsKey(qualifiedTaskName);
    }

    /**
     * Whether a run of this task is in flight right now. Only tracked for tasks that forbid
     * overlapping execution (the default) — a task with {@code ALLOW_OVERLAPPING_EXECUTION = TRUE}
     * needs no in-flight bookkeeping, so it always reports false.
     */
    public boolean hasRunningExecutions(final String qualifiedTaskName) {
        return runningTasks.contains(qualifiedTaskName);
    }
}
