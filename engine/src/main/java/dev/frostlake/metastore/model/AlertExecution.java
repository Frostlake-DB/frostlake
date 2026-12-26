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
package dev.frostlake.metastore.model;

import java.time.Instant;

/** One evaluation of an alert, as ALERT_HISTORY reports it. */
public final class AlertExecution {

    private final Instant scheduledTime;
    private final Instant completedTime;
    private final String state;
    private final String errorMessage;
    private final String scheduledFrom;
    private final String conditionQueryId;
    private final String actionQueryId;
    private final boolean autoSuspended;
    /** The configuration string the alert held when the evaluation ran, or null. */
    private String config;

    /**
     * @param scheduledTime when the evaluation was due
     * @param completedTime when it finished
     * @param state its outcome: {@code TRIGGERED}, {@code CONDITION_FALSE}, {@code CONDITION_FAILED} or
     *              {@code ACTION_FAILED}
     * @param errorMessage the failure's message, or null
     * @param scheduledFrom what started it: {@code SCHEDULE}, {@code EXECUTE ALERT} or {@code TRIGGER}
     * @param conditionQueryId the query that evaluated the condition, or null when it has none
     * @param actionQueryId the query that ran the action, or null when it has none
     * @param autoSuspended whether the evaluation's failure suspended the alert
     */
    public AlertExecution(final Instant scheduledTime, final Instant completedTime, final String state,
                          final String errorMessage, final String scheduledFrom, final String conditionQueryId,
                          final String actionQueryId, final boolean autoSuspended) {
        this.scheduledTime = scheduledTime;
        this.completedTime = completedTime;
        this.state = state;
        this.errorMessage = errorMessage;
        this.scheduledFrom = scheduledFrom;
        this.conditionQueryId = conditionQueryId;
        this.actionQueryId = actionQueryId;
        this.autoSuspended = autoSuspended;
    }

    /** The evaluation as the one whose failure suspended the alert. */
    public AlertExecution suspending() {
        return new AlertExecution(scheduledTime, completedTime, state, errorMessage, scheduledFrom, conditionQueryId,
            actionQueryId, true).configured(config);
    }

    /**
     * Records the configuration string stored on the alert at the time of the evaluation, as ALERT_HISTORY's CONFIG
     * tells it (documented).
     *
     * @param held the alert's configuration then, or null when it had none
     * @return this evaluation
     */
    public AlertExecution configured(final String held) {
        this.config = held;
        return this;
    }

    /** The configuration string the alert held when the evaluation ran, or null. */
    public String getConfig() {
        return config;
    }

    /** The query that evaluated the condition, or null. */
    public String getConditionQueryId() {
        return conditionQueryId;
    }

    /** The query that ran the action, or null when none ran. */
    public String getActionQueryId() {
        return actionQueryId;
    }

    /** Whether the evaluation's failure suspended the alert. */
    public boolean isAutoSuspended() {
        return autoSuspended;
    }

    /** When the evaluation was due. */
    public Instant getScheduledTime() {
        return scheduledTime;
    }

    /** When the evaluation finished. */
    public Instant getCompletedTime() {
        return completedTime;
    }

    /** The outcome. */
    public String getState() {
        return state;
    }

    /** The failure's message, or null. */
    public String getErrorMessage() {
        return errorMessage;
    }

    /** What started the evaluation. */
    public String getScheduledFrom() {
        return scheduledFrom;
    }

    /** Whether the evaluation failed, in its condition or its action. */
    public boolean failed() {
        return "CONDITION_FAILED".equals(state) || "ACTION_FAILED".equals(state);
    }
}
