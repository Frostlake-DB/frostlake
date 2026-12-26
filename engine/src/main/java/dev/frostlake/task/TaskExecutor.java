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

import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.metastore.model.Alert;
import dev.frostlake.metastore.model.AlertExecution;
import dev.frostlake.metastore.model.NewDataWatch;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.TaskExecution;
import dev.frostlake.storage.ResultSet;
import java.util.List;
import java.util.Map;

/**
 * Interface for executing SQL statements for tasks
 */
public interface TaskExecutor {
    /**
     * Execute a SQL statement
     * @param sql The SQL statement to execute
     * @return Number of rows affected
     */
    int execute(final String sql);

    /**
     * Execute a query and return its result sets — used to evaluate a task's WHEN condition. An
     * implementation MUST override this; the default throws rather than returning an empty list,
     * because an empty result would make a WHEN condition silently evaluate as "run the task".
     */
    default List<ResultSet> executeQuery(final String sql) {
        throw new UnsupportedOperationException("TaskExecutor.executeQuery must be implemented");
    }

    /**
     * Evaluate a task's WHEN condition. The scheduler composes the query for itself and it is no statement of the
     * task's, so an implementation runs it without a query ID or a history row. This default runs it through
     * {@link #executeQuery}.
     *
     * @param sql the composed condition query
     * @return its result sets
     */
    default List<ResultSet> evaluateCondition(final String sql) {
        return executeQuery(sql);
    }

    /**
     * The history row of the statement this executor ran last, which a task run reports: its query id and the code
     * of the error it failed with. This default knows none.
     *
     * @return the row, or null
     */
    default QueryHistory lastRecordedQuery() {
        return null;
    }

    /**
     * The user the calling session runs as, as CURRENT_USER() names it: who an EXECUTE TASK or a RESUME is by. This
     * default knows none.
     *
     * @return the user's name, or null
     */
    default String currentUser() {
        return null;
    }

    /**
     * Run one task run or alert evaluation as a session of its own, apart from whatever session started it: its
     * own transaction, statement history and session settings. This default just runs it.
     *
     * @param run the run
     */
    default void runInOwnSession(final Runnable run) {
        run.run();
    }

    /**
     * {@link #runInOwnSession(Runnable)} for a session that starts with parameters of its own, as a task's run
     * starts with the parameters the task sets. This default leaves the parameters aside.
     *
     * @param run        the run
     * @param parameters the parameters the session starts with, by name, each as its text
     */
    default void runInOwnSession(final Runnable run, final Map<String, String> parameters) {
        runInOwnSession(run);
    }

    /**
     * {@link #runInOwnSession(Runnable, Map)} for a session that acts with the role owning what runs: a task or an
     * alert always runs with its owner role's privileges, whoever starts it and whichever session is current when it
     * starts (documented). This default leaves the role aside.
     *
     * @param run        the run
     * @param parameters the parameters the session starts with, by name, each as its text; null for none
     * @param owner      the role owning the task or the alert, or null to take the starting session's roles
     */
    default void runAsOwner(final Runnable run, final Map<String, String> parameters, final String owner) {
        runInOwnSession(run, parameters);
    }

    /**
     * Run what the scheduler starts on a thread of its own - a task's scheduled run, an alert's scheduled evaluation,
     * a dynamic table's scheduled refresh - holding the engine as a session's statement holds it, so that no
     * statement of a session runs meanwhile and the run's own checkpoint sees no session's work half done. A
     * statement of the run that meets a table or a stream another session's open transaction holds waits for it as
     * a session's statement does, the engine given up for that long. This default just runs it.
     *
     * @param work what the scheduler runs
     */
    default void runScheduled(final Runnable work) {
        work.run();
    }

    /**
     * {@link #runScheduled} for the dynamic tables' scheduled refreshes, which may let the engine go while one of
     * them computes and take it again to publish what it computed: the work holds the engine as a session's
     * statement that runs alone holds it, and nothing beside it that it could not let go. Where the engine cannot be
     * let go so - there is nobody it runs beside, or what is held must be kept - the work runs as any scheduled
     * run does. This default does that.
     *
     * @param work the refreshes of one hold of the sweep
     */
    default void runRefreshing(final Runnable work) {
        runScheduled(work);
    }

    /**
     * Start watching the table or the view an alert on new data reads, in the session's current schema. This default
     * watches nothing.
     *
     * @param alertName the alert's name
     * @param condition the alert's condition
     * @param replaced  whether the source took the place of the one watched before, whose every row is then new
     * @return the watch, or null when there is nothing to watch
     */
    default NewDataWatch watchNewData(final String alertName, final String condition, final boolean replaced) {
        return null;
    }

    /**
     * Run a look the scheduler takes on a thread of its own to see whether anything is due - it reads the catalog
     * and changes nothing - sharing the engine as a query does, so that no session's statement waits for it. This
     * default just runs it.
     *
     * @param look what the scheduler looks at
     */
    default void runLooking(final Runnable look) {
        look.run();
    }

    /**
     * A task's run is in its history, or a root's count of failed graph runs has changed: told once the task holds it,
     * for what keeps it across a restart. This default keeps nothing.
     *
     * @param key       the scheduler key the catalog holds the task under
     * @param task      the task
     * @param run       the run, or null where only the task's state changed
     * @param suspended whether the task's last run is the one that suspended it
     */
    default void taskRan(final String key, final Task task, final TaskExecution run, final boolean suspended) {
    }

    /**
     * {@link #taskRan} for an alert's evaluation.
     *
     * @param database  the alert's database
     * @param schema    its schema
     * @param alert     the alert
     * @param execution the evaluation
     */
    default void alertEvaluated(final String database, final String schema, final Alert alert,
                                final AlertExecution execution) {
    }

    /**
     * Whether the calling thread replays a statement whose runs the write-ahead log has replayed already: it starts
     * none. This default never does.
     *
     * @return true during such a replay
     */
    default boolean ranAlready() {
        return false;
    }

    /**
     * Lets the statements that wait for the engine run before what the scheduler runs next: called between two
     * {@link #runScheduled} of one round - the dynamic tables' sweep refreshes one due table after the other - on
     * the scheduler's thread, which holds nothing of the engine then. It comes back once every statement that waited
     * for the engine when it was called has been given it. This default comes back at once.
     */
    default void standBehindWaiting() {
    }
}
