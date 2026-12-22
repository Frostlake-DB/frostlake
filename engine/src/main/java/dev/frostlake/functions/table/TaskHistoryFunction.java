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

package dev.frostlake.functions.table;

import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.functions.TableFunction;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.TaskExecution;
import dev.frostlake.metastore.model.TaskExecutionState;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.task.TaskGraphs;
import dev.frostlake.task.TaskRoots;
import dev.frostlake.task.TaskTrigger;
import dev.frostlake.types.ObjectType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * INFORMATION_SCHEMA.TASK_HISTORY() table function
 * Syntax: SELECT * FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY())
 *         SELECT * FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY(TASK_NAME => 'my_task'))
 *         SELECT * FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY(RESULT_LIMIT => 100))
 */
public class TaskHistoryFunction extends TableFunction {

    /** How far ahead a pending fire is listed — measured to the hour on the account. */
    private static final int LOOK_AHEAD_DAYS = 8;
    /** The state of a failed run that suspended its task: "task failed, and was automatically suspended". */
    private static final String AUTO_SUSPENDED = "FAILED_AND_AUTO_SUSPENDED";

    private final Catalog catalog;

    /** Where SCHEDULED_TIME stands among the columns. */
    private static final int SCHEDULED_TIME = 9;

    /** Which tasks the session may read about (see TaskSight); null reads about every one. */
    private final TaskSight sight;

    public TaskHistoryFunction(final Catalog catalog) {
        this(catalog, null);
    }

    /**
     * The function reading only about the tasks the session sees.
     *
     * @param catalog the catalog
     * @param sight   which tasks the session sees, or null for every one
     */
    public TaskHistoryFunction(final Catalog catalog, final TaskSight sight) {
        super("TASK_HISTORY");
        this.catalog = catalog;
        this.sight = sight;
    }

    @Override
    public void validateArgs(final Map<String, Object> namedArgs) {
        // All args are optional
    }

    /** The listing's columns are fixed, so a query over it is planned with their types before any row is read. */
    @Override
    public List<ResultSetColumn> outputColumns(final Map<String, Object> namedArgs) {
        return columns();
    }

    @Override
    public ResultSet execute(final Map<String, Object> namedArgs) {
        final List<ResultSetColumn> columns = columns();
        // A name given as NULL is a name not given, as the other arguments read a NULL.
        final String filterTaskName = namedArgs.get("TASK_NAME") != null
            ? namedArgs.get("TASK_NAME").toString().toUpperCase(Locale.ROOT).replaceAll("^'|'$", "") : null;
        final int resultLimit = TaskGraphRuns.limit(namedArgs.get("RESULT_LIMIT"), 100);
        final HistoryTimeRange range = new HistoryTimeRange("TASK_HISTORY", "SCHEDULED_TIME_RANGE", namedArgs,
            HistoryTimeRange.TASKS_KEPT_FOR);
        final boolean errorOnly = TaskGraphRuns.flag(namedArgs.get("ERROR_ONLY"), false);
        final String rootTaskId = TaskGraphRuns.text(namedArgs.get("ROOT_TASK_ID"));

        final List<Row> rows = new ArrayList<>();

        // TASK_HISTORY spans the account in Snowflake, not the current schema — callers routinely
        // filter with database_name/schema_name predicates while sitting in another schema, so scan
        // every schema and stamp each row with its owning database and schema.
        try {
            for (final Database database : catalog.readAllDatabases()) {
                for (final Schema schema : database.getAllSchemas()) {
                    final TaskRoots roots = new TaskRoots(schema);
                    for (final Task task : schema.getTasks()) {
                        if (filterTaskName != null && !task.getName().toUpperCase(Locale.ROOT).equals(filterTaskName)) continue;
                        // Only the tasks the session may read about are listed (see TaskSight).
                        if (sight != null && !sight.sees(schema, task)) {
                            continue;
                        }
                        // Looked for only where the task has a row to list: most tasks of an account have none.
                        final boolean lists = task.isActive() && task.getSchedule() != null
                            || !task.getRunningRuns().isEmpty() || !task.getExecutionHistory().isEmpty();
                        final Task root = lists ? roots.of(task) : null;
                        if (!lists || rootTaskId != null && (root == null || !rootTaskId.equals(root.getId()))) {
                            continue;
                        }
                        // Live lists the next fire of every STARTED task as a SCHEDULED row, for as
                        // long as that fire is within EIGHT DAYS of now — measured to the hour: a fire
                        // 7 days 23 hours out is listed and one 8 days out is not.
                        final Instant next = task.getNextRunTime();
                        if (!errorOnly && task.isActive() && task.getSchedule() != null && next != null
                                && !next.isAfter(Instant.now().plus(Duration.ofDays(LOOK_AHEAD_DAYS)))
                                && range.holds(next)) {
                            rows.add(row(task, schema, "SCHEDULED", null, next, null, null, root, next,
                                TaskTrigger.SCHEDULE.reported(), 1, null, task.getResumedBy()));
                        }
                        final List<TaskExecution> runs = new ArrayList<>(task.getExecutionHistory());
                        runs.addAll(task.getRunningRuns());
                        for (int i = runs.size() - 1; i >= 0; i--) {
                            final TaskExecution run = runs.get(i);
                            if (!range.holds(run.getScheduledInstant())
                                    || errorOnly && !TaskExecutionState.FAILED.name().equals(run.getState())) {
                                continue;
                            }
                            rows.add(row(task, schema, run.isAutoSuspended() ? AUTO_SUSPENDED : run.getState(),
                                run.getErrorMessage(),
                                run.getScheduledInstant(), run.getStartInstant(), run.getEndInstant(), root,
                                graphRunTime(root, task, run), run.getScheduledFrom(), run.getAttempt(), run,
                                run.getScheduledByUser()));
                        }
                    }
                }
            }
        } catch (final Exception e) {
            // Return empty on any catalog inconsistency
        }

        return new ResultSet(columns, TaskGraphRuns.newestFirst(rows, SCHEDULED_TIME, resultLimit));
    }

    /**
     * The output columns, as the account orders and types them: every text unsized, the four times
     * TIMESTAMP_LTZ, the versions, the run id, the attempt and the job id NUMBER(38,0); GRAPH_ID ends the row.
     */
    private static List<ResultSetColumn> columns() {
        return DeclaredColumnTypes.typed(Arrays.asList(
            new ResultSetColumn("QUERY_ID", TaskGraphRuns.TEXT),
            new ResultSetColumn("NAME", TaskGraphRuns.TEXT),
            new ResultSetColumn("DATABASE_NAME", TaskGraphRuns.TEXT),
            new ResultSetColumn("SCHEMA_NAME", TaskGraphRuns.TEXT),
            new ResultSetColumn("QUERY_TEXT", TaskGraphRuns.TEXT),
            new ResultSetColumn("CONDITION_TEXT", TaskGraphRuns.TEXT),
            new ResultSetColumn("STATE", TaskGraphRuns.TEXT),
            new ResultSetColumn("ERROR_CODE", TaskGraphRuns.TEXT),
            new ResultSetColumn("ERROR_MESSAGE", TaskGraphRuns.TEXT),
            // TIMESTAMP_LTZ at the true instant, as the documentation types them: a host-local text in these cells
            // read hours off on a host outside UTC and compared as a string.
            new ResultSetColumn("SCHEDULED_TIME", ShowResultHelpers.CREATED_ON),
            new ResultSetColumn("QUERY_START_TIME", ShowResultHelpers.CREATED_ON),
            new ResultSetColumn("NEXT_SCHEDULED_TIME", ShowResultHelpers.CREATED_ON),
            new ResultSetColumn("COMPLETED_TIME", ShowResultHelpers.CREATED_ON),
            new ResultSetColumn("ROOT_TASK_ID", TaskGraphRuns.TEXT),
            new ResultSetColumn("GRAPH_VERSION", TaskGraphRuns.WHOLE_NUMBER),
            new ResultSetColumn("RUN_ID", TaskGraphRuns.WHOLE_NUMBER),
            new ResultSetColumn("RETURN_VALUE", TaskGraphRuns.TEXT),
            new ResultSetColumn("SCHEDULED_FROM", TaskGraphRuns.TEXT),
            new ResultSetColumn("ATTEMPT_NUMBER", TaskGraphRuns.WHOLE_NUMBER),
            new ResultSetColumn("CONFIG", TaskGraphRuns.TEXT),
            new ResultSetColumn("QUERY_HASH", TaskGraphRuns.TEXT),
            new ResultSetColumn("QUERY_HASH_VERSION", TaskGraphRuns.WHOLE_NUMBER),
            new ResultSetColumn("QUERY_PARAMETERIZED_HASH", TaskGraphRuns.TEXT),
            new ResultSetColumn("QUERY_PARAMETERIZED_HASH_VERSION", TaskGraphRuns.WHOLE_NUMBER),
            new ResultSetColumn("GRAPH_RUN_GROUP_ID", TaskGraphRuns.TEXT),
            new ResultSetColumn("BACKFILL_INFO", new ObjectType()),
            new ResultSetColumn("SPCS_JOB_ID", TaskGraphRuns.WHOLE_NUMBER),
            new ResultSetColumn("SCHEDULED_BY_USER", TaskGraphRuns.TEXT),
            new ResultSetColumn("GRAPH_ID", TaskGraphRuns.TEXT)));
    }

    /**
     * One run's row. ROOT_TASK_ID, RUN_ID and GRAPH_RUN_GROUP_ID name the graph run it belongs to, as the task
     * graph functions name it. A run that ran tells the query that ran the task's statement — its id, the code of
     * the error it failed with, and the hashes QUERY_HISTORY gives the statement — and the user it was scheduled by;
     * a scheduled run tells no query, the user who resumed the task, and the fire after its own (live-verified). The
     * run that ran tells the configuration it used, NULL when none was set (documented). The engine keeps one version
     * of a graph and records no container job or graph object, so those cells are NULL.
     */
    private static Row row(final Task task, final Schema schema, final String state, final String errorMessage,
                           final Instant scheduled, final Instant started, final Instant ended,
                           final Task root, final Instant graphRunTime, final String scheduledFrom,
                           final int attempt, final TaskExecution ran, final String scheduledBy) {
        final Long runId = root == null ? null : TaskGraphs.runId(graphRunTime);
        final String queryId = ran == null ? null : ran.getQueryId();
        final String hash = queryId == null ? null : QueryHistoryFunction.textHash(task.getSqlStatement());
        return new Row(Arrays.<Object>asList(
            queryId,
            task.getName(),
            schema.getDatabaseName(),
            schema.getName(),
            task.getSqlStatement(),
            task.getCondition(),
            state,
            ran == null ? null : ran.getErrorCode(),
            errorMessage,
            ShowResultHelpers.createdOn(scheduled),
            ShowResultHelpers.createdOn(started),
            ran == null ? ShowResultHelpers.createdOn(TaskGraphs.fireAfter(task, scheduled)) : null,
            ShowResultHelpers.createdOn(ended),
            root == null ? null : root.getId(),
            Long.valueOf(1L),
            runId,
            ran == null ? null : ran.getReturnValue(),
            scheduledFrom,
            Long.valueOf(attempt),
            ran == null ? null : ran.getConfig(),
            hash, hash == null ? null : Long.valueOf(2L), hash, hash == null ? null : Long.valueOf(1L),
            runId == null ? null : TaskGraphs.graphRunGroupId(root, runId),
            null, null, scheduledBy, null));
    }

    /**
     * When the graph run a task's run belongs to was scheduled: a root's first-attempt run's own time, and for a
     * retry's run or another task's the time of the root's last first-attempt run that began no later than it.
     */
    private static Instant graphRunTime(final Task root, final Task task, final TaskExecution run) {
        if (root == null || root == task && run.getAttempt() == 1) {
            return run.getScheduledInstant();
        }
        Instant scheduled = null;
        for (final TaskExecution rootRun : root.getExecutionHistory()) {
            if (rootRun.getStartInstant() != null && run.getStartInstant() != null
                    && !rootRun.getStartInstant().isAfter(run.getStartInstant()) && rootRun.getAttempt() == 1
                    && !TaskTrigger.MANUAL_RETRY.reported().equals(rootRun.getScheduledFrom())) {
                scheduled = rootRun.getScheduledInstant();
            }
        }
        return scheduled;
    }
}
