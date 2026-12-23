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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A SYSTEM$WAIT in a block's own expression - a condition, an assignment, a RETURN - gives the engine up for the
 * wait as a CALL of it between two statements does: a block that runs beside other sessions kept sharing the engine
 * there, and held up every session behind the first that asked for it alone. Over the sessions of a concurrent
 * engine and over in-process connections, with sessions computing beside each other and one at a time. An
 * expression that reads a query as well sleeps the wait once it has its value, the engine given up then: what it
 * reads before and after the call is of one state of each table.
 */
public class BlockExpressionWaitTest {

    private static final int WAITER = 0;
    private static final int OTHER = 1;
    private static final String WAIT = "dev.frostlake.executor.SystemWait";
    private static final String SLEEPER = "dev.frostlake.executor.DeferredWaits";
    private static final String CANCELED = "REFUSED SQL execution canceled";

    private EngineSessions sessions;

    @AfterEach
    public void close() throws SQLException {
        if (sessions != null) {
            sessions.close();
        }
    }

    private void open(final boolean direct, final boolean parallelWrites) {
        sessions = new EngineSessions(direct, parallelWrites);
        sessions.say(WAITER, "CREATE DATABASE bw");
        sessions.sayAll("USE SCHEMA bw.PUBLIC");
        sessions.say(WAITER, "CREATE TABLE t (id INT)");
        sessions.say(WAITER, "INSERT INTO t VALUES (1), (2)");
        sessions.say(WAITER, "ALTER SESSION SET QUERY_TAG = 'waits'");
    }

    /** While the block waits another session takes the engine alone, then lists the block and cancels it. */
    private void theEngineIsGivenUpFor(final boolean direct, final String block) throws InterruptedException {
        final String[] waited = new String[1];
        final Thread waiting = sessions.sent(WAITER, block, waited);
        EngineSessions.awaitInside(waiting, WAIT, waited);
        assertEquals(direct ? "0" : "Table MADE_MEANWHILE successfully created.",
            sessions.say(OTHER, "CREATE OR REPLACE TABLE made_meanwhile (x INT)"));
        final String running = sessions.say(OTHER, """
            SELECT query_id FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY())
            WHERE execution_status = 'RUNNING' AND query_tag = 'waits' ORDER BY start_time LIMIT 1""");
        assertTrue(running.matches("[0-9a-f-]{36}"), "the waiting block is listed RUNNING: " + running
            + ", and answered " + waited[0]);
        assertEquals("query [" + running + "] terminated.",
            sessions.say(OTHER, "SELECT SYSTEM$CANCEL_QUERY('" + running + "')"));
        EngineSessions.join(waiting, "the waiting block was canceled");
        assertEquals(CANCELED, waited[0], block);
    }

    private void aWaitInABlocksExpressionGivesTheEngineUp(final boolean direct, final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        theEngineIsGivenUpFor(direct,
            "BEGIN IF (SYSTEM$WAIT(30) IS NOT NULL) THEN RETURN 'waited'; END IF; RETURN 'unreached'; END");
        theEngineIsGivenUpFor(direct, """
            DECLARE n INT DEFAULT 0;
            BEGIN
                WHILE (SYSTEM$WAIT(30) IS NULL) DO n := n + 1; END WHILE;
                RETURN n;
            END""");
        theEngineIsGivenUpFor(direct, "BEGIN LET w VARCHAR := SYSTEM$WAIT(30); RETURN w; END");
        theEngineIsGivenUpFor(direct, "BEGIN RETURN SYSTEM$WAIT(30) || ' and returned'; END");
    }

    @Test
    public void aWaitInABlocksExpressionGivesTheEngineUpOverSessions() throws InterruptedException {
        aWaitInABlocksExpressionGivesTheEngineUp(false, false);
    }

    @Test
    public void aWaitInABlocksExpressionGivesTheEngineUpOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        aWaitInABlocksExpressionGivesTheEngineUp(false, true);
    }

    @Test
    public void aWaitInABlocksExpressionGivesTheEngineUpOverConnections() throws InterruptedException {
        aWaitInABlocksExpressionGivesTheEngineUp(true, false);
    }

    @Test
    public void aWaitInABlocksExpressionGivesTheEngineUpOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        aWaitInABlocksExpressionGivesTheEngineUp(true, true);
    }

    /**
     * The expression counts the table's rows before and after its wait; another session adds a row, sent while the
     * expression sleeps. Both counts are of the table as it stood before the row: the wait is slept once the
     * expression has read both.
     */
    private void anExpressionThatReadsAQueryReadsOneState(final boolean direct, final boolean parallelWrites,
                                                          final String block)
            throws InterruptedException, SQLException {
        open(direct, parallelWrites);
        final String[] waited = new String[1];
        final Thread waiting = sessions.sent(WAITER, block, waited);
        EngineSessions.awaitInsideMethod(waiting, SLEEPER, "sleep", waited);
        final String[] added = new String[1];
        final Thread adding = sessions.sent(OTHER, "INSERT INTO t VALUES (3)", added);
        EngineSessions.join(waiting, "the waiting block ended");
        EngineSessions.join(adding, "the other session's INSERT ended");
        assertEquals("2 waited 1 seconds 2", waited[0], block);
        assertEquals("3", sessions.say(WAITER, "SELECT COUNT(*) FROM t"));
        sessions.close();
        sessions = null;
    }

    private void everyExpressionThatReadsAQueryReadsOneState(final boolean direct, final boolean parallelWrites)
            throws InterruptedException, SQLException {
        anExpressionThatReadsAQueryReadsOneState(direct, parallelWrites, """
            BEGIN
                LET both VARCHAR := (SELECT COUNT(*) FROM t) || ' ' || SYSTEM$WAIT(1) || ' ' || (SELECT COUNT(*) FROM t);
                RETURN both;
            END""");
        anExpressionThatReadsAQueryReadsOneState(direct, parallelWrites, """
            DECLARE both VARCHAR;
            BEGIN
                both := (SELECT COUNT(*) FROM t) || ' ' || SYSTEM$WAIT(1) || ' ' || (SELECT COUNT(*) FROM t);
                RETURN both;
            END""");
        anExpressionThatReadsAQueryReadsOneState(direct, parallelWrites, """
            BEGIN
                RETURN (SELECT COUNT(*) FROM t) || ' ' || SYSTEM$WAIT(1) || ' ' || (SELECT COUNT(*) FROM t);
            END""");
        anExpressionThatReadsAQueryReadsOneState(direct, parallelWrites, """
            BEGIN
                IF ((SELECT COUNT(*) FROM t) = 2 AND SYSTEM$WAIT(1) IS NOT NULL AND (SELECT COUNT(*) FROM t) = 2) THEN
                    RETURN '2 waited 1 seconds 2';
                END IF;
                RETURN 'two states';
            END""");
    }

    @Test
    public void everyExpressionThatReadsAQueryReadsOneStateOverSessions() throws InterruptedException, SQLException {
        everyExpressionThatReadsAQueryReadsOneState(false, false);
    }

    @Test
    public void everyExpressionThatReadsAQueryReadsOneStateOverSessionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        everyExpressionThatReadsAQueryReadsOneState(false, true);
    }

    @Test
    public void everyExpressionThatReadsAQueryReadsOneStateOverConnections()
            throws InterruptedException, SQLException {
        everyExpressionThatReadsAQueryReadsOneState(true, false);
    }

    @Test
    public void everyExpressionThatReadsAQueryReadsOneStateOverConnectionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        everyExpressionThatReadsAQueryReadsOneState(true, true);
    }
}
