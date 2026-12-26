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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The queries of one expression of a block read one state of each table, as the subqueries of one query do. Where
 * sessions compute beside each other each part of the expression took what it needed of the engine for itself, and
 * another session's INSERT was applied between two of them: {@code (SELECT COUNT(*) …) || … || (SELECT COUNT(*) …)}
 * answered two counts of one table. The expression here calls a function between its two queries that returns when
 * the test lets it, and the other session's INSERT is sent meanwhile. Either it stands still, waiting for what the
 * expression holds, until the expression has its value - which is then of the table before the row - or, where the
 * expression reads without holding the data, it runs at once and the expression reads all of its parts again: its
 * value is of the table after the row. Over the sessions of a concurrent engine and over in-process connections,
 * with sessions computing beside each other and one at a time.
 */
public class BlockExpressionQueriesReadOneStateTest {

    private static final int READER = 0;
    private static final int WRITER = 1;

    /** Opened by the function as the expression reaches it, between its two queries. */
    private static volatile CountDownLatch reached;

    /** Opened by the test to let the function return. */
    private static volatile CountDownLatch let;

    private EngineSessions sessions;

    /**
     * Called by the function the expressions call: tells the test that the expression stands between its queries,
     * and returns once the test lets it.
     *
     * @param n what to return
     * @return {@code n}
     * @throws InterruptedException when the calling thread is interrupted
     */
    public static int heldUntilLet(final int n) throws InterruptedException {
        reached.countDown();
        if (!let.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("the test never let the function return");
        }
        return n;
    }

    @AfterEach
    public void close() throws SQLException {
        if (let != null) {
            let.countDown();
        }
        if (sessions != null) {
            sessions.close();
        }
    }

    private void open(final boolean direct, final boolean parallelWrites) {
        sessions = new EngineSessions(direct, parallelWrites);
        sessions.say(READER, "CREATE DATABASE bq");
        sessions.sayAll("USE SCHEMA bq.PUBLIC");
        sessions.say(READER, "CREATE TABLE t (id INT)");
        sessions.say(READER, "INSERT INTO t VALUES (1), (2)");
        assertEquals(direct ? "0" : "Function HELD_UNTIL_LET successfully created.", sessions.say(READER, """
            CREATE FUNCTION held_until_let(n INT) RETURNS INT LANGUAGE JAVA HANDLER = 'Held.until' AS $$
            class Held {
                public static int until(int n) throws Exception {
                    return dev.frostlake.transaction.BlockExpressionQueriesReadOneStateTest.heldUntilLet(n);
                }
            }
            $$"""));
    }

    /**
     * Returns once a thread stands still in the engine's own locks, waiting for what another request holds, or has
     * ended.
     *
     * @return true where it stands still, false where it has ended
     */
    private static boolean heldUp(final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(EngineSessions.LONG_WAIT_MILLIS);
        while (System.nanoTime() < deadline) {
            if (!thread.isAlive()) {
                return false;
            }
            final Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING
                    || state == Thread.State.BLOCKED) {
                for (final StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getClassName().startsWith("dev.frostlake.")) {
                        // The innermost frame of the engine's: its locks, or something else it waits in.
                        if (frame.getClassName().startsWith("dev.frostlake.Engine")) {
                            return true;
                        }
                        break;
                    }
                }
            }
            Thread.onSpinWait();
        }
        fail("the other session's INSERT neither ran nor came to wait for the engine");
        return false;
    }

    /**
     * @param before what the block answers from the table as it stood before the other session's row
     * @param after  what it answers from the table with the row
     */
    private void theQueriesOfAnExpressionReadOneState(final boolean direct, final boolean parallelWrites,
                                                      final String block, final String before, final String after)
            throws InterruptedException, SQLException {
        open(direct, parallelWrites);
        reached = new CountDownLatch(1);
        let = new CountDownLatch(1);
        final String[] read = new String[1];
        final Thread reading = sessions.sent(READER, block, read);
        assertTrue(reached.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS),
            "the expression never reached its function: " + read[0]);
        final String[] added = new String[1];
        final Thread adding = sessions.sent(WRITER, "INSERT INTO t VALUES (3)", added);
        final boolean waits = heldUp(adding);
        if (!parallelWrites) {
            assertTrue(waits, "sessions run one at a time: the INSERT waits for the block");
        }
        let.countDown();
        EngineSessions.join(reading, "the block ended");
        EngineSessions.join(adding, "the other session's INSERT ended");
        if (!waits) {
            // The row was there before the expression had read its second query: it read both again.
            assertEquals(after, read[0], block);
        } else if (!parallelWrites) {
            assertEquals(before, read[0], block);
        } else {
            assertTrue(before.equals(read[0]) || after.equals(read[0]), block + " answered " + read[0]);
        }
        assertEquals("1", added[0], block);
        assertEquals("3", sessions.say(READER, "SELECT COUNT(*) FROM t"));
        sessions.close();
        sessions = null;
    }

    private void theQueriesOfEveryExpressionReadOneState(final boolean direct, final boolean parallelWrites)
            throws InterruptedException, SQLException {
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            BEGIN
                LET both VARCHAR := (SELECT COUNT(*) FROM t) || ' ' || held_until_let(1) || ' '
                    || (SELECT COUNT(*) FROM t);
                RETURN both;
            END""", "2 1 2", "3 1 3");
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            DECLARE both VARCHAR;
            BEGIN
                both := (SELECT COUNT(*) FROM t) || ' ' || held_until_let(1) || ' ' || (SELECT COUNT(*) FROM t);
                RETURN both;
            END""", "2 1 2", "3 1 3");
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            BEGIN
                RETURN (SELECT COUNT(*) FROM t) || ' ' || held_until_let(1) || ' ' || (SELECT COUNT(*) FROM t);
            END""", "2 1 2", "3 1 3");
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            BEGIN
                RETURN (SELECT COUNT(*) FROM t) * 10 + held_until_let(0) + (SELECT COUNT(*) FROM t);
            END""", "22", "33");
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            BEGIN
                IF ((SELECT COUNT(*) FROM t) = 2 AND held_until_let(1) = 1 AND (SELECT COUNT(*) FROM t) = 3) THEN
                    RETURN 'two states';
                END IF;
                RETURN 'one state';
            END""", "one state", "one state");
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            DECLARE turns INT DEFAULT 0;
            BEGIN
                WHILE ((SELECT COUNT(*) FROM t) = 2 AND held_until_let(1) = 1 AND (SELECT COUNT(*) FROM t) = 3) DO
                    turns := turns + 1;
                    BREAK;
                END WHILE;
                RETURN turns;
            END""", "0", "0");
        // Inside the block's own transaction.
        theQueriesOfAnExpressionReadOneState(direct, parallelWrites, """
            BEGIN
                BEGIN TRANSACTION;
                LET both VARCHAR := (SELECT COUNT(*) FROM t) || ' ' || held_until_let(1) || ' '
                    || (SELECT COUNT(*) FROM t);
                COMMIT;
                RETURN both;
            END""", "2 1 2", "3 1 3");
    }

    @Test
    public void theQueriesOfEveryExpressionReadOneStateOverSessions() throws InterruptedException, SQLException {
        theQueriesOfEveryExpressionReadOneState(false, false);
    }

    @Test
    public void theQueriesOfEveryExpressionReadOneStateOverSessionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        theQueriesOfEveryExpressionReadOneState(false, true);
    }

    @Test
    public void theQueriesOfEveryExpressionReadOneStateOverConnections() throws InterruptedException, SQLException {
        theQueriesOfEveryExpressionReadOneState(true, false);
    }

    @Test
    public void theQueriesOfEveryExpressionReadOneStateOverConnectionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        theQueriesOfEveryExpressionReadOneState(true, true);
    }
}
