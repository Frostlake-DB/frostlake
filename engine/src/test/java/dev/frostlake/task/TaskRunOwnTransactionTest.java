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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * EXECUTE TASK inside an open transaction runs the task before it answers, so a run that meets what that very
 * transaction holds could wait for it for good: the run is refused as a deadlock is, and the transaction goes on. So
 * it is where another session stands between the two: one the run waits for, itself waiting for the transaction.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class TaskRunOwnTransactionTest {

    private ConcurrentDatabaseEngine engine;
    private SessionContext first;
    private SessionContext second;

    @BeforeEach
    public void open() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_TRANSACTION_DEADLOCK_DETECTION_SECONDS, "1");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        first = engine.createSession();
        second = engine.createSession();
        say(first, "CREATE DATABASE d");
        say(first, "USE d.PUBLIC");
        say(second, "USE d.PUBLIC");
        say(first, "CREATE TABLE t (id INT, v INT)");
        say(first, "INSERT INTO t VALUES (1, 1)");
        say(first, "CREATE TABLE u (id INT, v INT)");
        say(first, "INSERT INTO u VALUES (1, 1)");
        say(first, "CREATE TASK bump AS UPDATE t SET v = v + 10");
        say(first, "CREATE TASK bump_u AS UPDATE u SET v = v + 10");
    }

    @AfterEach
    public void close() {
        engine.shutdown();
    }

    private String say(final SessionContext session, final String sql) {
        final dev.frostlake.storage.ResultSet rows = engine.executeQuery(sql, session);
        final StringBuilder out = new StringBuilder();
        while (rows.next()) {
            out.append(out.length() == 0 ? "" : " ;; ");
            for (int i = 0; i < rows.getColumnCount(); i++) {
                out.append(i == 0 ? "" : "|").append(rows.getValue(i));
            }
        }
        return out.toString();
    }

    private String lastRun(final String task) {
        return say(second, "SELECT state, error_message FROM TABLE(INFORMATION_SCHEMA.TASK_HISTORY()) WHERE name = '"
            + task + "' ORDER BY scheduled_time DESC LIMIT 1");
    }

    private static void assertDeadlock(final String run) {
        assertTrue(run.startsWith("FAILED|") && run.endsWith("was aborted because a deadlock with this lock was "
            + "detected."), run);
    }

    @Test
    public void aRunThatMeetsItsStartersTableIsRefused() {
        say(first, "BEGIN");
        say(first, "UPDATE t SET v = 2");
        say(first, "EXECUTE TASK bump");
        assertDeadlock(lastRun("BUMP"));
        say(first, "COMMIT");
        assertEquals("1|2", say(first, "SELECT id, v FROM t"));
        say(first, "EXECUTE TASK bump");
        assertEquals("1|12", say(first, "SELECT id, v FROM t"));
    }

    @Test
    public void soIsOneOfASessionWithAutocommitOff() {
        say(first, "ALTER SESSION SET AUTOCOMMIT = FALSE");
        say(first, "UPDATE t SET v = 2");
        say(first, "EXECUTE TASK bump");
        assertDeadlock(lastRun("BUMP"));
        say(first, "COMMIT");
        assertEquals("1|2", say(second, "SELECT id, v FROM t"));
    }

    @Test
    public void aRunOverAnotherTableGoesOn() {
        say(first, "BEGIN");
        say(first, "UPDATE t SET v = 2");
        say(first, "EXECUTE TASK bump_u");
        assertEquals("1|11", say(second, "SELECT id, v FROM u"));
        say(first, "ROLLBACK");
        assertEquals("1|1", say(second, "SELECT id, v FROM t"));
    }

    @Test
    public void aRunThatWaitsForASessionWaitingForItsStarterIsADeadlock() throws InterruptedException {
        say(first, "BEGIN");
        say(first, "UPDATE t SET v = 2");
        say(second, "BEGIN");
        say(second, "UPDATE u SET v = 3");
        final AtomicReference<String> waited = new AtomicReference<String>();
        final Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    waited.set(say(second, "UPDATE t SET v = v + 100"));
                } catch (final RuntimeException refused) {
                    waited.set(String.valueOf(refused.getMessage()));
                }
            }
        });
        waiter.setDaemon(true);
        waiter.start();
        final SessionContext third = engine.createSession();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!say(third, "SHOW LOCKS IN ACCOUNT").contains("|WAITING|")) {
            if (!waiter.isAlive() || System.nanoTime() > deadline) {
                fail("the second session never waited for the first: " + waited.get());
            }
            Thread.sleep(20L);
        }
        // The run began waiting last, so it is the one refused; the session waiting goes on once the starter ends.
        say(first, "EXECUTE TASK bump_u");
        say(first, "COMMIT");
        waiter.join(TimeUnit.SECONDS.toMillis(60));
        assertEquals("1|0", waited.get());
        assertDeadlock(lastRun("BUMP_U"));
        say(second, "COMMIT");
        assertEquals("1|102", say(first, "SELECT id, v FROM t"));
        assertEquals("1|3", say(first, "SELECT id, v FROM u"));
    }
}
