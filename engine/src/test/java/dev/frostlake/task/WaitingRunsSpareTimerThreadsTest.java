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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Scheduled runs that wait for a table another session's open transaction holds do not keep the scheduler's other
 * timers from firing: however many of them wait, on however many of the timers' threads, a task that is due
 * runs, and once the holder ends the waiting runs go on and the timers have the threads they started with. The
 * threads kept for waiting runs are bounded ({@code tasks.maxThreads}): past the bound a run waits on the thread
 * it runs on, and a timer that falls due while every thread waits fires once a run goes on.
 *
 * <p>Engine internals - the timers are made to fall due on the scheduler's own threads - so the class is
 * embedded-only. Each case runs with sessions' statements one at a time and computed beside each other.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class WaitingRunsSpareTimerThreadsTest {

    private ConcurrentDatabaseEngine concurrent;
    private SessionContext holder;
    private SessionContext other;

    private void start(final boolean parallelWrites) {
        start(parallelWrites, null);
    }

    /** Starts the engine, its scheduler keeping at most as many threads as given, or its default where null. */
    private void start(final boolean parallelWrites, final String mostThreads) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        if (mostThreads != null) {
            properties.setProperty(EngineConfig.PROP_TASKS_MAX_THREADS, mostThreads);
        }
        concurrent = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        holder = concurrent.createSession();
        other = concurrent.createSession();
        say(other, "CREATE DATABASE wst_db");
        say(other, "USE SCHEMA wst_db.public");
        say(holder, "USE SCHEMA wst_db.public");
        say(other, "CREATE TABLE t (id INT, v INT)");
        say(other, "INSERT INTO t VALUES (1, 1)");
        say(other, "CREATE TABLE seen (n INT)");
        say(other, "CREATE TASK free SCHEDULE = '60 MINUTE' AS INSERT INTO seen VALUES (1)");
        say(other, "ALTER TASK free RESUME");
    }

    @AfterEach
    public void tearDown() {
        if (concurrent != null) {
            concurrent.shutdown();
        }
    }

    /** A statement's rows as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal. */
    private String say(final SessionContext session, final String sql) {
        try {
            final ResultSet rows = concurrent.executeQuery(sql, session);
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    private TaskScheduler scheduler() {
        return concurrent.getEngine().getTaskScheduler();
    }

    /** Waits until a query answers as expected; fails with its last answer where it never does. */
    private void awaitAnswer(final String expected, final String sql, final String never) {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        String answer = say(other, sql);
        while (!expected.equals(answer)) {
            if (System.nanoTime() > deadline) {
                fail(never + ": " + sql + " => " + answer);
            }
            Thread.yield();
            answer = say(other, sql);
        }
    }

    /** As many tasks as given, each changing the held row, each made to fall due on a thread of the pool. */
    private void runsComeToWait(final int runs) {
        for (int i = 1; i <= runs; i++) {
            say(other, "CREATE TASK bump" + i + " SCHEDULE = '60 MINUTE' AS UPDATE t SET v = v + 10 WHERE id = 1");
            say(other, "ALTER TASK bump" + i + " RESUME");
        }
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        for (int i = 1; i <= runs; i++) {
            scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "BUMP" + i));
        }
        awaitAnswer(String.valueOf(runs),
            "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name LIKE 'BUMP%'"
                + " AND state = 'EXECUTING'", "the runs never all came to run");
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (waiting() < runs) {
            if (System.nanoTime() > deadline) {
                fail("only " + waiting() + " of " + runs + " runs came to wait for the held table");
            }
            Thread.yield();
        }
    }

    /** How many statements SHOW LOCKS lists as waiting. */
    private int waiting() {
        int waiting = 0;
        for (final String row : say(other, "SHOW LOCKS IN ACCOUNT").split(" ;; ")) {
            if (row.contains("|WAITING|")) {
                waiting++;
            }
        }
        return waiting;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDueTaskRunsWhileAsManyRunsWaitAsTheTimersHaveThreads(final boolean parallelWrites) {
        start(parallelWrites);
        assertEquals(4, scheduler().timerThreads());
        runsComeToWait(4);
        assertEquals(8, scheduler().timerThreads(), "a thread more for each run that waits");
        scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "FREE"));
        awaitAnswer("1", "SELECT COUNT(*) FROM seen", "the due task never ran beside the waiting runs");
        say(holder, "COMMIT");
        awaitAnswer("4", "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name LIKE 'BUMP%'"
            + " AND state = 'SUCCEEDED'", "the waiting runs never ended");
        assertEquals("1|42", say(other, "SELECT id, v FROM t"));
        assertEquals(4, scheduler().timerThreads(), "the timers have the threads they started with");
        assertEquals("", say(other, "SHOW LOCKS IN ACCOUNT"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aDueTaskRunsWhileMoreRunsWaitThanTheTimersHaveThreads(final boolean parallelWrites) {
        start(parallelWrites);
        runsComeToWait(6);
        assertEquals(10, scheduler().timerThreads());
        scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "FREE"));
        awaitAnswer("1", "SELECT COUNT(*) FROM seen", "the due task never ran beside the waiting runs");
        // The holder gives up instead: the runs go on over the row as it was.
        say(holder, "ROLLBACK");
        awaitAnswer("6", "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name LIKE 'BUMP%'"
            + " AND state = 'SUCCEEDED'", "the waiting runs never ended");
        assertEquals("1|61", say(other, "SELECT id, v FROM t"));
        assertEquals(4, scheduler().timerThreads());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theTimersKeepNoMoreThreadsThanTheirBoundAndADueTaskRunsOnTheOneLeft(final boolean parallelWrites) {
        start(parallelWrites, "6");
        runsComeToWait(5);
        assertEquals(6, scheduler().timerThreads(), "four, and two more for the five runs that wait");
        assertEquals(5, scheduler().waitingRuns());
        scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "FREE"));
        awaitAnswer("1", "SELECT COUNT(*) FROM seen", "the due task never ran on the thread left");
        say(holder, "COMMIT");
        awaitAnswer("5", "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name LIKE 'BUMP%'"
            + " AND state = 'SUCCEEDED'", "the waiting runs never ended");
        assertEquals("1|52", say(other, "SELECT id, v FROM t"));
        awaitNoRunWaits();
        assertEquals(4, scheduler().timerThreads(), "the timers have the threads they started with");
        assertTrue(scheduler().mostTimerThreadsStarted() <= 6,
            "threads at one time: " + scheduler().mostTimerThreadsStarted());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aTaskDueWhileEveryThreadOfTheBoundWaitsRunsOnceTheRunsGoOn(final boolean parallelWrites) {
        start(parallelWrites, "6");
        runsComeToWait(6);
        assertEquals(6, scheduler().timerThreads(), "no thread more past the bound");
        assertEquals(6, scheduler().waitingRuns(), "every run that waits is counted, past the bound too");
        scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "FREE"));
        assertEquals("0", say(other, "SELECT COUNT(*) FROM seen"), "no thread is left for the due task");
        say(holder, "ROLLBACK");
        awaitAnswer("1", "SELECT COUNT(*) FROM seen", "the due task never ran after the waiting runs went on");
        awaitAnswer("6", "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name LIKE 'BUMP%'"
            + " AND state = 'SUCCEEDED'", "the waiting runs never ended");
        assertEquals("1|61", say(other, "SELECT id, v FROM t"));
        awaitNoRunWaits();
        assertEquals(4, scheduler().timerThreads(), "the timers have the threads they started with");
        assertTrue(scheduler().mostTimerThreadsStarted() <= 6,
            "threads at one time: " + scheduler().mostTimerThreadsStarted());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aBoundBelowTheTimersOwnThreadsIsTheirOwnThreads(final boolean parallelWrites) {
        start(parallelWrites, "1");
        runsComeToWait(3);
        assertEquals(4, scheduler().timerThreads());
        assertEquals(3, scheduler().waitingRuns());
        scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "FREE"));
        awaitAnswer("1", "SELECT COUNT(*) FROM seen", "the due task never ran on the thread left");
        say(holder, "COMMIT");
        awaitAnswer("3", "SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name LIKE 'BUMP%'"
            + " AND state = 'SUCCEEDED'", "the waiting runs never ended");
        assertEquals("1|32", say(other, "SELECT id, v FROM t"));
        assertTrue(scheduler().mostTimerThreadsStarted() <= 4,
            "threads at one time: " + scheduler().mostTimerThreadsStarted());
    }

    /** Waits until no run is counted as waiting: a run counts until it holds the engine again. */
    private void awaitNoRunWaits() {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (scheduler().waitingRuns() > 0) {
            if (System.nanoTime() > deadline) {
                fail(scheduler().waitingRuns() + " runs still count as waiting");
            }
            Thread.yield();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRunThatGivesUpAtItsLockTimeoutGivesItsThreadBack(final boolean parallelWrites) {
        start(parallelWrites);
        say(other, "CREATE TASK bump SCHEDULE = '60 MINUTE' LOCK_TIMEOUT = 1 AS UPDATE t SET v = v + 10 WHERE id = 1");
        say(other, "ALTER TASK bump RESUME");
        say(holder, "BEGIN");
        say(holder, "UPDATE t SET v = v + 1 WHERE id = 1");
        scheduler().fallDueOnPool(TaskScheduler.schedulerKey("WST_DB", "PUBLIC", "BUMP"));
        awaitAnswer("FAILED|000627", "SELECT state, error_code FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY())"
            + " WHERE name = 'BUMP' AND state <> 'SCHEDULED'", "the run never gave up");
        assertEquals(4, scheduler().timerThreads());
        say(holder, "COMMIT");
        assertEquals("1|2", say(other, "SELECT id, v FROM t"));
    }
}
