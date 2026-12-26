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

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task execution semantics driven through {@code EXECUTE TASK} (synchronous — no timing-sensitive
 * scheduler assertions): the task's SQL runs, WHEN conditions gate execution, SHOW TASKS reflects
 * RESUME/SUSPEND state, and AFTER dependency chains cascade — a resumed child (and grandchild)
 * runs once its predecessor completes, while suspended children and children of a failed parent
 * do not run.
 */
public class TaskExecutionTest extends BaseDatabaseTest {

    private static final String TASK_EXECUTION =
        "runs a task and asserts what it did: on a real account EXECUTE TASK is an asynchronous, "
        + "scheduler-driven run that needs task/warehouse privileges, so the effect is not observable "
        + "synchronously (and the failure/retry bookkeeping asserted here lives on the embedded engine)";

    private ResultSet run(final String sql) {
        return engine.executeQuery(sql);
    }

    private long logCount() {
        return ((Number) run("SELECT COUNT(*) FROM tlog").getRows().get(0).getValue(0)).longValue();
    }

    @Test
    public void executeTaskRunsItsSql() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        engine.execute("CREATE TASK t1 SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES (1)");
        engine.execute("EXECUTE TASK t1");
        assertEquals(1L, logCount());
    }

    @Test
    public void showTasksReflectsResumeAndSuspend() {
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        engine.execute("CREATE TASK t1 SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES (1)");
        assertEquals("suspended", taskState("t1"));
        engine.execute("ALTER TASK t1 RESUME");
        assertEquals("started", taskState("t1"));
        engine.execute("ALTER TASK t1 SUSPEND");
        assertEquals("suspended", taskState("t1"));
    }

    private String taskState(final String taskName) {
        final ResultSet rs = run("SHOW TASKS");
        for (int i = 0; i < rs.getRowCount(); i++) {
            if (taskName.equalsIgnoreCase(String.valueOf(rs.getRows().get(i).getValue(1)))) {
                return String.valueOf(rs.getRows().get(i).getValue(rs.getColumnIndex("state")));
            }
        }
        throw new AssertionError("Task not found in SHOW TASKS: " + taskName);
    }

    // WHEN gates execution: skipped while false, runs once true (stream-driven, the canonical use).
    @Test
    public void whenConditionGatesExecution() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        engine.execute("CREATE TABLE src (id INTEGER)");
        engine.execute("CREATE STREAM st ON TABLE src");
        engine.execute(
            "CREATE TASK t2 SCHEDULE = '1 MINUTE' WHEN SYSTEM$STREAM_HAS_DATA('st')"
            + " AS INSERT INTO tlog VALUES (1)");
        engine.execute("EXECUTE TASK t2");
        assertEquals(0L, logCount()); // no stream data: skipped
        engine.execute("INSERT INTO src VALUES (1)");
        engine.execute("EXECUTE TASK t2");
        assertEquals(1L, logCount()); // stream has data: ran
    }

    // ── AFTER dependency chains ────────────────────────────────────────────────────────────────────

    @Test
    public void afterChainRunsResumedChild() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK parent SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('p')");
        engine.execute("CREATE TASK child AFTER parent AS INSERT INTO tlog VALUES ('c')");
        engine.execute("ALTER TASK child RESUME");
        engine.execute("EXECUTE TASK parent");
        final ResultSet rs = run("SELECT v FROM tlog ORDER BY v");
        assertEquals(2, rs.getRowCount());
        assertEquals("c", rs.getRows().get(0).getValue(0));
        assertEquals("p", rs.getRows().get(1).getValue(0));
    }

    @Test
    public void afterChainSkipsSuspendedChild() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK parent SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('p')");
        engine.execute("CREATE TASK child AFTER parent AS INSERT INTO tlog VALUES ('c')");
        engine.execute("EXECUTE TASK parent");
        final ResultSet rs = run("SELECT v FROM tlog");
        assertEquals(1, rs.getRowCount());
        assertEquals("p", rs.getRows().get(0).getValue(0));
    }

    @Test
    public void afterChainCascadesToGrandchild() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK gen1 SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('a')");
        engine.execute("CREATE TASK gen2 AFTER gen1 AS INSERT INTO tlog VALUES ('b')");
        engine.execute("CREATE TASK gen3 AFTER gen2 AS INSERT INTO tlog VALUES ('c')");
        engine.execute("ALTER TASK gen2 RESUME");
        engine.execute("ALTER TASK gen3 RESUME");
        engine.execute("EXECUTE TASK gen1");
        assertEquals(3L, logCount());
    }

    // A WHEN condition built of anything but comparisons, conversions and the task functions is refused as the
    // task is created, whatever it would answer.
    @Test
    public void whenOfArithmeticIsRefusedAtCreate() {
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        final String refusal = "Invalid expression for task condition expression. Only some data type conversions "
            + "and the following functions are allowed: [SYSTEM$GET_PREDECESSOR_RETURN_VALUE, "
            + "SYSTEM$PREDECESSORS_STATE, SYSTEM$STREAM_HAS_DATA, SYSTEM$TASK_COMPLETION_STATE]. Please see the "
            + "documentation for more details.";
        assertEquals(refusal, assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE TASK t3 WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' WHEN 1 / 0 = 1 AS "
                    + "INSERT INTO tlog VALUES (1)");
            }
        }).getMessage());
        assertEquals(0, run("SHOW TASKS LIKE 'T3'").getRowCount());
    }

    // Arithmetic, another function, a list of values to be IN and a concatenation are refused alike; a conversion
    // function is taken.
    @Test
    public void whenOfAnythingButComparisonsAndConversionsIsRefusedAtCreate() {
        final String refusal = "Invalid expression for task condition expression. Only some data type conversions "
            + "and the following functions are allowed: [SYSTEM$GET_PREDECESSOR_RETURN_VALUE, "
            + "SYSTEM$PREDECESSORS_STATE, SYSTEM$STREAM_HAS_DATA, SYSTEM$TASK_COMPLETION_STATE]. Please see the "
            + "documentation for more details.";
        final String[] conditions = {"1 + 1 = 2", "CURRENT_DATE() > '2020-01-01'::DATE", "1 IN (1, 2)",
            "'a' || 'b' = 'ab'"};
        for (int i = 0; i < conditions.length; i++) {
            final String create = "CREATE TASK tw" + i + " WAREHOUSE = COMPUTE_WH WHEN " + conditions[i]
                + " AS SELECT 1";
            assertEquals(refusal, assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() {
                    engine.execute(create);
                }
            }, create).getMessage(), create);
        }
        engine.execute("CREATE TASK twc WAREHOUSE = COMPUTE_WH WHEN TO_BOOLEAN('true') AS SELECT 1");
        assertEquals(1, run("SHOW TASKS LIKE 'TWC'").getRowCount());
        assertEquals(1, run("SHOW TASKS LIKE 'TW%'").getRowCount());
    }

    // The same judgement meets a condition set later, and a function that is none of the allowed ones.
    @Test
    public void whenOfAnotherFunctionIsRefused() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        engine.execute("CREATE TASK t5 SCHEDULE = '60 MINUTE' WHEN 1 = 1 AS INSERT INTO tlog VALUES (1)");
        final String refusal = "Invalid expression for task condition expression. Only some data type conversions "
            + "and the following functions are allowed: [SYSTEM$GET_PREDECESSOR_RETURN_VALUE, "
            + "SYSTEM$PREDECESSORS_STATE, SYSTEM$STREAM_HAS_DATA, SYSTEM$TASK_COMPLETION_STATE]. Please see the "
            + "documentation for more details.";
        assertEquals(refusal, assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("ALTER TASK t5 MODIFY WHEN 1 / 0 = 1");
            }
        }).getMessage());
        assertEquals(refusal, assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE TASK t6 SCHEDULE = '60 MINUTE' WHEN CURRENT_DATE() > '2020-01-01' AS "
                    + "INSERT INTO tlog VALUES (1)");
            }
        }).getMessage());
        engine.execute("ALTER TASK t5 MODIFY WHEN NOT (1 > 2) AND '1'::INT = 1 AND TRUE");
        engine.execute("EXECUTE TASK t5");
        assertEquals(1L, logCount());
    }

    // A WHEN condition that cannot be evaluated fails the run (it must not execute unconditionally): the run is
    // listed FAILED with the condition's own error and code, and its statement never runs.
    @Test
    public void whenEvaluationErrorFailsRun() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        engine.execute("CREATE TASK t4 WAREHOUSE = COMPUTE_WH SCHEDULE = '60 MINUTE' WHEN "
            + "SYSTEM$STREAM_HAS_DATA('NOSUCH_STREAM') AS INSERT INTO tlog VALUES (2)");
        engine.execute("EXECUTE TASK t4");
        assertEquals(0L, logCount());
        final ResultSet history = run("SELECT NAME, STATE, ERROR_CODE, ERROR_MESSAGE, QUERY_ID FROM "
            + "TABLE(INFORMATION_SCHEMA.TASK_HISTORY(RESULT_LIMIT => 20)) ORDER BY NAME");
        assertEquals(1, history.getRowCount());
        assertEquals("T4", history.getRows().get(0).getValue(0));
        assertEquals("FAILED", history.getRows().get(0).getValue(1));
        assertEquals("001046", history.getRows().get(0).getValue(2));
        assertEquals("SQL compilation error:\nInvalid value ['NOSUCH_STREAM'] for function "
            + "'SYSTEM$STREAM_HAS_DATA', parameter 1: must be a valid stream name",
            history.getRows().get(0).getValue(3));
        // A condition that answers FALSE is still a skipped run, told apart from the failed one.
        engine.execute("CREATE TABLE src (a INT)");
        engine.execute("CREATE STREAM st ON TABLE src");
        engine.execute("CREATE TASK t7 SCHEDULE = '60 MINUTE' WHEN SYSTEM$STREAM_HAS_DATA('ST') AS "
            + "INSERT INTO tlog VALUES (3)");
        engine.execute("EXECUTE TASK t7");
        final ResultSet skipped = run("SELECT STATE, ERROR_CODE, ERROR_MESSAGE FROM "
            + "TABLE(INFORMATION_SCHEMA.TASK_HISTORY(TASK_NAME => 'T7'))");
        assertEquals(1, skipped.getRowCount());
        assertEquals("SKIPPED", skipped.getRows().get(0).getValue(0));
        assertEquals("0040003", skipped.getRows().get(0).getValue(1));
        assertEquals("Conditional expression for task evaluated to false.", skipped.getRows().get(0).getValue(2));
        assertEquals(0L, logCount());
    }

    // SYSTEM$TASK_DEPENDENTS_ENABLE resumes dependent tasks, after which the DAG cascades.
    @Test
    public void taskDependentsEnableResumesChildren() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK parent SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('p')");
        engine.execute("CREATE TASK child AFTER parent AS INSERT INTO tlog VALUES ('c')");
        run("SELECT SYSTEM$TASK_DEPENDENTS_ENABLE('parent')");
        assertEquals("started", taskState("child"));
        engine.execute("EXECUTE TASK parent");
        assertEquals(2L, logCount());
    }

    // A failed parent does not cascade to its children.
    @Test
    public void failedParentDoesNotCascade() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK parent SCHEDULE = '1 MINUTE' AS INSERT INTO no_such_table VALUES ('p')");
        engine.execute("CREATE TASK child AFTER parent AS INSERT INTO tlog VALUES ('c')");
        engine.execute("ALTER TASK child RESUME");
        engine.execute("EXECUTE TASK parent");
        assertEquals(0L, logCount());
    }

    // ── scheduler fidelity (Phase 2) ───────────────────────────────────────────────────────────────

    private Task taskModel(final String name) {
        return engine.getCatalog().getDatabase("TEST_DB").getSchema("TEST_SCHEMA")
            .getTask(name.toUpperCase(Locale.ROOT));
    }

    // A daily cron arms for the next midnight in its own zone — a calendar instant, not an interval
    // counted from the RESUME.
    @Test
    public void cronDailyArmsForTheNextMidnightInItsZone() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v INTEGER)");
        engine.execute("CREATE TASK ct SCHEDULE = 'USING CRON 0 0 * * * UTC' AS INSERT INTO tlog VALUES (1)");
        engine.execute("ALTER TASK ct RESUME");
        final ZonedDateTime midnight = ZonedDateTime.now(ZoneOffset.UTC).toLocalDate().plusDays(1)
            .atStartOfDay(ZoneOffset.UTC);
        final Instant next = taskModel("ct").getNextRunTime();
        assertEquals(midnight.toInstant(), next,
            "a daily cron arms for the next midnight UTC, got " + next);
        engine.execute("ALTER TASK ct SUSPEND");
    }

    @Test
    public void suspendAfterConsecutiveFailures() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute(
            "CREATE TASK failing SCHEDULE = '1 MINUTE' SUSPEND_TASK_AFTER_NUM_FAILURES = 2"
            + " AS INSERT INTO no_such_table VALUES (1)");
        engine.execute("EXECUTE TASK failing");
        assertEquals("suspended", taskState("failing")); // still suspended (never resumed), 1 failure
        engine.execute("EXECUTE TASK failing");
        assertEquals(2, taskModel("failing").getFailureCount());
        assertEquals("suspended", taskState("failing"));
    }

    // A success resets the consecutive-failure streak.
    @Test
    public void successResetsFailureStreak() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute(
            "CREATE TASK flaky SCHEDULE = '1 MINUTE' SUSPEND_TASK_AFTER_NUM_FAILURES = 2"
            + " AS INSERT INTO maybe_t VALUES (1)");
        engine.execute("EXECUTE TASK flaky");            // fails: table missing
        assertEquals(1, taskModel("flaky").getFailureCount());
        engine.execute("CREATE TABLE maybe_t (v INTEGER)");
        engine.execute("EXECUTE TASK flaky");            // succeeds — streak resets
        assertEquals(0, taskModel("flaky").getFailureCount());
        engine.execute("DROP TABLE maybe_t");
        engine.execute("EXECUTE TASK flaky");            // fails again: streak restarts at 1
        assertEquals(1, taskModel("flaky").getFailureCount());
    }

    // TASK_AUTO_RETRY_ATTEMPTS: one EXECUTE of a failing task records 1 + N attempts.
    @Test
    public void autoRetryRecordsEachAttempt() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute(
            "CREATE TASK retrying SCHEDULE = '1 MINUTE' TASK_AUTO_RETRY_ATTEMPTS = 2"
            + " AS INSERT INTO no_such_table VALUES (1)");
        engine.execute("EXECUTE TASK retrying");
        assertEquals(3, taskModel("retrying").getExecutionHistory().size());
        assertEquals("FAILED", taskModel("retrying").getExecutionHistory().get(2).getState());
    }

    // A task is scheduled OR a DAG child — never both.
    @Test
    public void afterPlusScheduleRejected() {
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK sched_parent SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('p')");
        final RuntimeException ex = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute("CREATE TASK bad_child SCHEDULE = '1 MINUTE' AFTER sched_parent"
                    + " AS INSERT INTO tlog VALUES ('c')");
            }
        });
        assertTrue(ex.getMessage().contains("Task BAD_CHILD cannot have both a schedule and a predecessor."),
            "unexpected message: " + ex.getMessage());
    }

    @Test
    public void dependentsEnableScopedToNamedRoot() {
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute("CREATE TASK p1 SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('p1')");
        engine.execute("CREATE TASK c1 AFTER p1 AS INSERT INTO tlog VALUES ('c1')");
        engine.execute("CREATE TASK p2 SCHEDULE = '1 MINUTE' AS INSERT INTO tlog VALUES ('p2')");
        engine.execute("CREATE TASK c2 AFTER p2 AS INSERT INTO tlog VALUES ('c2')");
        run("SELECT SYSTEM$TASK_DEPENDENTS_ENABLE('p1')");
        assertEquals("started", taskState("c1"));
        assertEquals("suspended", taskState("c2")); // the OTHER root's child stays suspended
    }

    // SYSTEM$SET_RETURN_VALUE in the parent is readable by the child via GET_PREDECESSOR_RETURN_VALUE.
    @Test
    public void predecessorReturnValueFlowsToChild() {
        Assumptions.assumeFalse(isLiveSnowflake(), TASK_EXECUTION);
        engine.execute("CREATE TABLE tlog (v VARCHAR)");
        engine.execute(
            "CREATE TASK parent SCHEDULE = '1 MINUTE' AS SELECT SYSTEM$SET_RETURN_VALUE('hello')");
        engine.execute(
            "CREATE TASK child AFTER parent"
            + " AS INSERT INTO tlog VALUES (SYSTEM$GET_PREDECESSOR_RETURN_VALUE())");
        engine.execute("ALTER TASK child RESUME");
        engine.execute("EXECUTE TASK parent");
        final ResultSet rs = run("SELECT v FROM tlog");
        assertEquals(1, rs.getRowCount());
        assertEquals("hello", rs.getRows().get(0).getValue(0));
    }
}
