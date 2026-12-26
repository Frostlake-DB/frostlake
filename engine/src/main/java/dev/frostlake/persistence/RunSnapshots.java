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

package dev.frostlake.persistence;

import dev.frostlake.metastore.model.AlertExecution;
import dev.frostlake.metastore.model.TaskExecution;
import dev.frostlake.metastore.model.TaskExecutionState;
import dev.frostlake.task.TaskTrigger;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/** The recorded runs of tasks and alerts to and from what a snapshot and the write-ahead log keep of them. */
public final class RunSnapshots {

    private RunSnapshots() {
    }

    /**
     * A task's run as it is kept.
     *
     * @param execution the run
     * @return what is kept
     */
    public static TaskExecutionSnapshot of(final TaskExecution execution) {
        final TaskExecutionSnapshot run = new TaskExecutionSnapshot();
        run.scheduledTime = execution.getScheduledTime();
        run.startTime = execution.getStartTime();
        run.endTime = execution.getEndTime();
        run.scheduledAt = execution.getScheduledInstant();
        run.startedAt = execution.getStartInstant();
        run.endedAt = execution.getEndInstant();
        run.state = execution.getState();
        run.errorMessage = execution.getErrorMessage();
        run.rowsAffected = execution.getRowsAffected();
        run.scheduledFrom = execution.getScheduledFrom();
        run.attempt = Integer.valueOf(execution.getAttempt());
        run.queryId = execution.getQueryId();
        run.errorCode = execution.getErrorCode();
        run.scheduledByUser = execution.getScheduledByUser();
        run.returnValue = execution.getReturnValue();
        run.autoSuspended = execution.isAutoSuspended();
        run.config = execution.getConfig();
        return run;
    }

    /**
     * A kept run of a task. One kept before runs kept instants holds them on the host's wall clock.
     *
     * @param run what was kept
     * @return the run
     */
    public static TaskExecution read(final TaskExecutionSnapshot run) {
        return new TaskExecution(run.scheduledAt != null ? run.scheduledAt : hostInstant(run.scheduledTime),
            run.startedAt != null ? run.startedAt : hostInstant(run.startTime),
            run.endedAt != null ? run.endedAt : hostInstant(run.endTime),
            TaskExecutionState.valueOf(run.state), run.errorMessage, run.rowsAffected,
            taskTrigger(run.scheduledFrom), run.attempt == null ? 1 : run.attempt.intValue())
            .ranAs(run.queryId, run.errorCode, run.scheduledByUser)
            .returning(run.returnValue).suspending(run.autoSuspended)
            .configured(run.config);
    }

    /**
     * An alert's evaluation as it is kept.
     *
     * @param execution the evaluation
     * @return what is kept
     */
    public static AlertExecutionSnapshot of(final AlertExecution execution) {
        final AlertExecutionSnapshot run = new AlertExecutionSnapshot();
        run.scheduledTime = execution.getScheduledTime();
        run.completedTime = execution.getCompletedTime();
        run.state = execution.getState();
        run.errorMessage = execution.getErrorMessage();
        run.scheduledFrom = execution.getScheduledFrom();
        run.conditionQueryId = execution.getConditionQueryId();
        run.actionQueryId = execution.getActionQueryId();
        run.autoSuspended = execution.isAutoSuspended();
        run.config = execution.getConfig();
        return run;
    }

    /**
     * A kept evaluation of an alert.
     *
     * @param run what was kept
     * @return the evaluation
     */
    public static AlertExecution read(final AlertExecutionSnapshot run) {
        return new AlertExecution(run.scheduledTime, run.completedTime, run.state, run.errorMessage, run.scheduledFrom,
            run.conditionQueryId, run.actionQueryId, run.autoSuspended).configured(run.config);
    }

    private static TaskTrigger taskTrigger(final String scheduledFrom) {
        for (final TaskTrigger trigger : TaskTrigger.values()) {
            if (trigger.reported().equals(scheduledFrom)) {
                return trigger;
            }
        }
        return TaskTrigger.SCHEDULE;
    }

    /** A time kept on the host's wall clock, as the instant it names; null for none. */
    private static Instant hostInstant(final LocalDateTime time) {
        return time == null ? null : time.atZone(ZoneId.systemDefault()).toInstant();
    }
}
