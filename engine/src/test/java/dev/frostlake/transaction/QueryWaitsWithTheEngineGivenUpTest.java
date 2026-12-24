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
 * A query that reads tables and calls SYSTEM$WAIT, sent as a request of its own, does not keep the engine for the
 * wait: it reads its rows, then sleeps what its waits add up to with the engine given up. Another session's DDL and
 * DML run meanwhile - they waited for the whole of the wait, and every session behind them - and list and cancel
 * the waiting query; the query answers the rows of the moment it read them, whatever was written while it slept,
 * none of them read after the wait. A wait a view's body holds is slept the same way. Over the
 * sessions of a concurrent engine and over in-process connections, with sessions computing beside each other and one
 * at a time.
 */
public class QueryWaitsWithTheEngineGivenUpTest {

    private static final int WAITER = 0;
    private static final int OTHER = 1;
    private static final String SLEEP = "dev.frostlake.executor.DeferredWaits";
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
        sessions.say(WAITER, "CREATE DATABASE qw");
        sessions.sayAll("USE SCHEMA qw.PUBLIC");
        sessions.say(WAITER, "CREATE TABLE t (id INT, v INT)");
        sessions.say(WAITER, "INSERT INTO t VALUES (1, 1), (2, 2)");
        sessions.say(WAITER, "CREATE TABLE u (k INT)");
        sessions.say(WAITER, "INSERT INTO u VALUES (10)");
        sessions.say(WAITER, "ALTER SESSION SET QUERY_TAG = 'waits'");
    }

    /** While the query sleeps another session changes the catalog and the table read, lists the query and cancels it. */
    private void theEngineIsGivenUpFor(final boolean direct, final String query) throws InterruptedException {
        final String[] waited = new String[1];
        final Thread waiting = sessions.sent(WAITER, query, waited);
        EngineSessions.awaitInsideMethod(waiting, SLEEP, "sleep", waited);
        assertEquals(direct ? "0" : "Table MADE_MEANWHILE successfully created.",
            sessions.say(OTHER, "CREATE OR REPLACE TABLE made_meanwhile (x INT)"));
        assertEquals(direct ? "2" : "2|0", sessions.say(OTHER, "UPDATE t SET v = v + 10"));
        final String running = sessions.say(OTHER, """
            SELECT query_id FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY())
            WHERE execution_status = 'RUNNING' AND query_tag = 'waits' ORDER BY start_time LIMIT 1""");
        assertTrue(running.matches("[0-9a-f-]{36}"), "the waiting query is listed RUNNING: " + running
            + ", and answered " + waited[0]);
        assertEquals("query [" + running + "] terminated.",
            sessions.say(OTHER, "SELECT SYSTEM$CANCEL_QUERY('" + running + "')"));
        EngineSessions.join(waiting, "the waiting query was canceled");
        assertEquals(CANCELED, waited[0]);
        sessions.say(OTHER, "UPDATE t SET v = v - 10");
    }

    private void aQueryOverRowsGivesTheEngineUpForItsWaits(final boolean direct, final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        theEngineIsGivenUpFor(direct, "SELECT id, SYSTEM$WAIT(30) AS w FROM t");
        theEngineIsGivenUpFor(direct, "SELECT SYSTEM$WAIT(30) AS w, COUNT(*) AS n FROM t");
        theEngineIsGivenUpFor(direct, "SELECT id FROM t WHERE SYSTEM$WAIT(30) IS NOT NULL");
        // A wait the query reaches through a view's body, which its own text does not show.
        sessions.say(WAITER, "CREATE VIEW slowly AS SELECT id, SYSTEM$WAIT(30) AS w FROM t");
        theEngineIsGivenUpFor(direct, "SELECT id, w FROM slowly");
        // Inside the session's open transaction the query reads the transaction's own changes, and sleeps the same.
        sessions.say(WAITER, "BEGIN");
        sessions.say(WAITER, "INSERT INTO u VALUES (11)");
        theEngineIsGivenUpFor(direct, "SELECT k, SYSTEM$WAIT(30) AS w FROM u");
        sessions.say(WAITER, "ROLLBACK");
    }

    @Test
    public void aQueryOverRowsGivesTheEngineUpForItsWaitsOverSessions() throws InterruptedException {
        aQueryOverRowsGivesTheEngineUpForItsWaits(false, false);
    }

    @Test
    public void aQueryOverRowsGivesTheEngineUpForItsWaitsOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        aQueryOverRowsGivesTheEngineUpForItsWaits(false, true);
    }

    @Test
    public void aQueryOverRowsGivesTheEngineUpForItsWaitsOverConnections() throws InterruptedException {
        aQueryOverRowsGivesTheEngineUpForItsWaits(true, false);
    }

    @Test
    public void aQueryOverRowsGivesTheEngineUpForItsWaitsOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        aQueryOverRowsGivesTheEngineUpForItsWaits(true, true);
    }

    /**
     * The query reads the second table before and after its wait, row by row; while it sleeps every table it read
     * is written, one is dropped and one gains a column. Its rows are those of the moment it read them.
     */
    private void theAnswerIsOfOneStateOfEachTable(final boolean direct, final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        final String[] waited = new String[1];
        final Thread waiting = sessions.sent(WAITER, """
            SELECT id, v, (SELECT COUNT(*) FROM u) AS before_it, SYSTEM$WAIT(1) AS w,
                   (SELECT MAX(k) FROM u) AS after_it
            FROM t ORDER BY id""", waited);
        EngineSessions.awaitInsideMethod(waiting, SLEEP, "sleep", waited);
        sessions.say(OTHER, "INSERT INTO u VALUES (20)");
        sessions.say(OTHER, "UPDATE t SET v = v + 10");
        sessions.say(OTHER, "INSERT INTO t VALUES (3, 3)");
        sessions.say(OTHER, "ALTER TABLE t ADD COLUMN z INT");
        sessions.say(OTHER, "DROP TABLE u");
        EngineSessions.join(waiting, "the waiting query ended");
        assertEquals("1|1|1|waited 1 seconds|10 ;; 2|2|1|waited 1 seconds|10", waited[0]);
        assertEquals("1|11|null ;; 2|12|null ;; 3|3|null", sessions.say(WAITER, "SELECT id, v, z FROM t ORDER BY id"));
    }

    @Test
    public void theAnswerIsOfOneStateOfEachTableOverSessions() throws InterruptedException {
        theAnswerIsOfOneStateOfEachTable(false, false);
    }

    @Test
    public void theAnswerIsOfOneStateOfEachTableOverSessionsComputingBesideEachOther() throws InterruptedException {
        theAnswerIsOfOneStateOfEachTable(false, true);
    }

    @Test
    public void theAnswerIsOfOneStateOfEachTableOverConnections() throws InterruptedException {
        theAnswerIsOfOneStateOfEachTable(true, false);
    }

    @Test
    public void theAnswerIsOfOneStateOfEachTableOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        theAnswerIsOfOneStateOfEachTable(true, true);
    }

    private void theQuerysTimeoutAndItsOtherShapesStand(final boolean direct, final boolean parallelWrites) {
        open(direct, parallelWrites);
        // The answer is the one a wait slept in place gives.
        assertEquals("waited 0 seconds|2", sessions.say(WAITER, "SELECT SYSTEM$WAIT(0) AS w, COUNT(*) AS n FROM t"));
        assertEquals("1|waited 1 milliseconds ;; 2|waited 1 milliseconds",
            sessions.say(WAITER, "SELECT id, SYSTEM$WAIT(1, 'MILLISECONDS') FROM t ORDER BY id"));
        // A RESULTSET's query, which a block runs, answers the same.
        assertEquals("1|waited 1 milliseconds ;; 2|waited 1 milliseconds",
            sessions.say(WAITER, "BEGIN LET r RESULTSET := (SELECT id, SYSTEM$WAIT(1, 'MILLISECONDS') FROM t "
                + "ORDER BY id); RETURN TABLE(r); END"));
        // The statement's timeout ends the sleep.
        sessions.say(WAITER, "ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
        assertEquals("REFUSED Statement reached its statement or warehouse timeout of 1 second(s) and was canceled.",
            sessions.say(WAITER, "SELECT id, SYSTEM$WAIT(30) FROM t"));
        sessions.say(WAITER, "ALTER SESSION UNSET STATEMENT_TIMEOUT_IN_SECONDS");
        // A query that fails does not sleep first.
        assertEquals("REFUSED Division by zero", sessions.say(WAITER, "SELECT SYSTEM$WAIT(30), 1 / (id - 1) FROM t"));
    }

    @Test
    public void theQuerysTimeoutAndItsOtherShapesStandOverSessions() {
        theQuerysTimeoutAndItsOtherShapesStand(false, false);
    }

    @Test
    public void theQuerysTimeoutAndItsOtherShapesStandOverSessionsComputingBesideEachOther() {
        theQuerysTimeoutAndItsOtherShapesStand(false, true);
    }

    @Test
    public void theQuerysTimeoutAndItsOtherShapesStandOverConnections() {
        theQuerysTimeoutAndItsOtherShapesStand(true, false);
    }

    @Test
    public void theQuerysTimeoutAndItsOtherShapesStandOverConnectionsComputingBesideEachOther() {
        theQuerysTimeoutAndItsOtherShapesStand(true, true);
    }
}
