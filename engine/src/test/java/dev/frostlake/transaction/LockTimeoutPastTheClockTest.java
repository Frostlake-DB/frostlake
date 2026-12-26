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

package dev.frostlake.transaction;

import dev.frostlake.DatabaseEngine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A lock wait longer than a clock of nanoseconds can count - some 292 years - still waits for the holder: it was
 * refused at once as having waited the whole time. A session takes no LOCK_TIMEOUT that long, so the wait itself is
 * asked; with the longest one a session takes, a statement waits until the holder ends and then runs, over the
 * sessions of a concurrent engine and over in-process connections, with sessions computing beside each other and one
 * at a time.
 */
public class LockTimeoutPastTheClockTest {

    private static final String LOCK_WAIT = "dev.frostlake.transaction.TableLockWait";

    /** The longest LOCK_TIMEOUT a session takes. */
    private static final String LONGEST_SET = "2147483647";

    private EngineSessions pair;

    @AfterEach
    public void close() throws SQLException {
        if (pair != null) {
            pair.close();
        }
    }

    private void aWaitOfAnyLengthWaits(final boolean direct, final boolean parallelWrites, final String seconds)
            throws InterruptedException {
        pair = new EngineSessions(direct, parallelWrites);
        pair.say(0, "CREATE DATABASE lt");
        pair.sayAll("USE SCHEMA lt.PUBLIC");
        pair.say(0, "CREATE TABLE t (id INT, v INT)");
        pair.say(0, "INSERT INTO t VALUES (1, 1)");
        final String set = pair.say(1, "ALTER SESSION SET LOCK_TIMEOUT = " + seconds);
        assertEquals(direct ? "0" : "Statement executed successfully.", set);
        pair.say(0, "BEGIN");
        pair.say(0, "UPDATE t SET v = v + 1");
        final String[] answered = new String[1];
        final Thread waiting = pair.sent(1, "UPDATE t SET v = v + 10", answered);
        EngineSessions.awaitInside(waiting, LOCK_WAIT, answered);
        pair.say(0, "COMMIT");
        EngineSessions.join(waiting, "the waiting UPDATE ended");
        assertEquals(direct ? "1" : "1|0", answered[0]);
        assertEquals("1|12", pair.say(0, "SELECT id, v FROM t"));
    }

    @Test
    public void overSessions() throws InterruptedException {
        aWaitOfAnyLengthWaits(false, false, LONGEST_SET);
    }

    @Test
    public void overSessionsComputingBesideEachOther() throws InterruptedException {
        aWaitOfAnyLengthWaits(false, true, LONGEST_SET);
    }

    @Test
    public void overConnections() throws InterruptedException {
        aWaitOfAnyLengthWaits(true, false, LONGEST_SET);
    }

    @Test
    public void overConnectionsComputingBesideEachOther() throws InterruptedException {
        aWaitOfAnyLengthWaits(true, true, LONGEST_SET);
    }

    /** The wait itself, asked to wait for a number of seconds no parameter holds. */
    private void theWaitItselfWaits(final long timeoutSeconds) throws InterruptedException {
        final DatabaseEngine engine = new DatabaseEngine();
        final TransactionManager transactions = engine.getTransactionManager();
        final CountDownLatch began = new CountDownLatch(1);
        final CountDownLatch waited = new CountDownLatch(1);
        final Transaction[] holder = new Transaction[1];
        final Thread holding = new Thread(new Runnable() {
            @Override
            public void run() {
                holder[0] = transactions.beginTransaction();
                began.countDown();
                try {
                    waited.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                transactions.rollback();
            }
        }, "lock-holder");
        holding.start();
        try {
            assertTrue(began.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS), "the holder began");
            final int[] pauses = new int[1];
            TableLockGate.register(new EngineLockRelease() {
                @Override
                public void release() {
                }

                @Override
                public void pause(final long millis) throws InterruptedException {
                    pauses[0]++;
                    waited.countDown();
                    holding.join(millis);
                }

                @Override
                public void reacquire() {
                }
            });
            new TableLockWait(holder[0], "D.PUBLIC.T", "T").await(transactions, timeoutSeconds, System.nanoTime(),
                300L, new LockWaitStop() {
                    @Override
                    public void check() {
                    }

                    @Override
                    public String waitingQueryId() {
                        return null;
                    }

                    @Override
                    public RuntimeException interrupted() {
                        return new IllegalStateException("interrupted");
                    }
                });
            assertTrue(pauses[0] > 0, "the statement waited for the holder");
        } finally {
            TableLockGate.unregister();
            waited.countDown();
            EngineSessions.join(holding, "the holder ended");
            engine.shutdown();
        }
    }

    @Test
    public void aTimeoutPastTheClockNeverPasses() throws InterruptedException {
        theWaitItselfWaits(9999999999999L);
        theWaitItselfWaits(Long.MAX_VALUE);
    }
}
