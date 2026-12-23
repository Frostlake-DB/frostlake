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
 * A statement that reads rows and calls SYSTEM$WAIT does not keep the engine for the wait when something of its
 * request runs after it either: a query a block or a procedure runs, a SELECT ... INTO, a RESULTSET's query, the
 * query a cursor opens over, an EXECUTE IMMEDIATE's, a LET or a condition that reads a query, a query a Java
 * handler sends, and one statement of a request of several. It reads its rows, and the time its waits add up to is
 * slept once it has ended, where a {@code CALL SYSTEM$WAIT} standing after it would give the engine up. Another
 * session's DDL and DML run meanwhile - they waited for the whole of the wait, and every session behind them - and
 * list and cancel the waiting request. Over the sessions of a concurrent engine and over in-process connections,
 * with sessions computing beside each other and one at a time.
 */
public class StatementWaitsSleptBetweenStatementsTest {

    private static final int WAITER = 0;
    private static final int OTHER = 1;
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
        sessions.say(WAITER, "CREATE DATABASE sw");
        sessions.sayAll("USE SCHEMA sw.PUBLIC");
        sessions.say(WAITER, "CREATE TABLE t (id INT, v INT)");
        sessions.say(WAITER, "INSERT INTO t VALUES (1, 1), (2, 2)");
        sessions.say(WAITER, "CREATE TABLE u (k INT)");
        sessions.say(WAITER, "INSERT INTO u VALUES (10)");
        sessions.say(WAITER, "CREATE VIEW slowly AS SELECT id, SYSTEM$WAIT(30) AS w FROM t");
        assertEquals(direct ? "0" : "Function ROWS_WAITED_FOR successfully created.", sessions.say(WAITER, """
            CREATE PROCEDURE rows_waited_for() RETURNS TABLE (id INT, w VARCHAR) LANGUAGE SQL AS $$
            BEGIN
                LET r RESULTSET := (SELECT id, SYSTEM$WAIT(30) AS w FROM t);
                RETURN TABLE(r);
            END $$"""));
        sessions.say(WAITER, "ALTER SESSION SET MULTI_STATEMENT_COUNT = 0");
        sessions.say(WAITER, "ALTER SESSION SET QUERY_TAG = 'waits'");
    }

    private void theEngineIsGivenUpFor(final boolean direct, final String request) throws InterruptedException {
        assertEquals(CANCELED, canceledWhileTheEngineIsGivenUp(direct, request), request);
    }

    /**
     * While the request sleeps another session changes the catalog and the table read, lists it and cancels it.
     *
     * @return what the canceled request answered
     */
    private String canceledWhileTheEngineIsGivenUp(final boolean direct, final String request)
            throws InterruptedException {
        final String[] waited = new String[1];
        final Thread waiting = sessions.sent(WAITER, request, waited);
        EngineSessions.awaitInsideMethod(waiting, SLEEPER, "sleep", waited);
        assertEquals(direct ? "0" : "Table MADE_MEANWHILE successfully created.",
            sessions.say(OTHER, "CREATE OR REPLACE TABLE made_meanwhile (x INT)"), request);
        assertEquals(direct ? "2" : "2|0", sessions.say(OTHER, "UPDATE t SET v = v + 10"), request);
        final String running = sessions.say(OTHER, """
            SELECT query_id FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY())
            WHERE execution_status = 'RUNNING' AND query_tag = 'waits' ORDER BY start_time LIMIT 1""");
        assertTrue(running.matches("[0-9a-f-]{36}"), "the waiting request is listed RUNNING: " + running
            + ", and answered " + waited[0]);
        assertEquals("query [" + running + "] terminated.",
            sessions.say(OTHER, "SELECT SYSTEM$CANCEL_QUERY('" + running + "')"), request);
        EngineSessions.join(waiting, "the waiting request was canceled");
        sessions.say(OTHER, "UPDATE t SET v = v - 10");
        return waited[0];
    }

    private void aStatementOfABlockGivesTheEngineUpForItsWaits(final boolean direct, final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        theEngineIsGivenUpFor(direct, "BEGIN SELECT id, SYSTEM$WAIT(30) AS w FROM t; RETURN 'unreached'; END");
        theEngineIsGivenUpFor(direct, """
            DECLARE n INT;
            BEGIN
                SELECT COUNT(*) INTO :n FROM t WHERE SYSTEM$WAIT(30) IS NOT NULL;
                RETURN n;
            END""");
        theEngineIsGivenUpFor(direct, """
            BEGIN
                LET r RESULTSET := (SELECT id, SYSTEM$WAIT(30) AS w FROM t);
                RETURN TABLE(r);
            END""");
        theEngineIsGivenUpFor(direct, """
            DECLARE c CURSOR FOR SELECT id, SYSTEM$WAIT(30) AS w FROM t;
            BEGIN
                OPEN c;
                CLOSE c;
                RETURN 'unreached';
            END""");
        // A cursor a FOR loop opens.
        theEngineIsGivenUpFor(direct, """
            DECLARE c CURSOR FOR SELECT id, SYSTEM$WAIT(30) AS w FROM t; turns INT DEFAULT 0;
            BEGIN
                FOR r IN c DO
                    turns := turns + 1;
                END FOR;
                RETURN turns;
            END""");
        theEngineIsGivenUpFor(direct,
            "BEGIN EXECUTE IMMEDIATE 'SELECT id, SYSTEM$WAIT(30) AS w FROM t'; RETURN 'unreached'; END");
        // After a statement of the block that wrote: the block holds more than a query does by then.
        theEngineIsGivenUpFor(direct, """
            BEGIN
                INSERT INTO u VALUES (5);
                SELECT id, SYSTEM$WAIT(30) AS w FROM t;
                RETURN 'unreached';
            END""");
        assertEquals("5 ;; 10", sessions.say(WAITER, "SELECT k FROM u ORDER BY k"));
    }

    @Test
    public void aStatementOfABlockGivesTheEngineUpForItsWaitsOverSessions() throws InterruptedException {
        aStatementOfABlockGivesTheEngineUpForItsWaits(false, false);
    }

    @Test
    public void aStatementOfABlockGivesTheEngineUpForItsWaitsOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        aStatementOfABlockGivesTheEngineUpForItsWaits(false, true);
    }

    @Test
    public void aStatementOfABlockGivesTheEngineUpForItsWaitsOverConnections() throws InterruptedException {
        aStatementOfABlockGivesTheEngineUpForItsWaits(true, false);
    }

    @Test
    public void aStatementOfABlockGivesTheEngineUpForItsWaitsOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        aStatementOfABlockGivesTheEngineUpForItsWaits(true, true);
    }

    private void aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaits(final boolean direct,
                                                                           final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        theEngineIsGivenUpFor(direct, "BEGIN LET w VARCHAR := (SELECT MAX(SYSTEM$WAIT(30)) FROM t); RETURN w; END");
        theEngineIsGivenUpFor(direct, """
            DECLARE w VARCHAR;
            BEGIN
                w := (SELECT MAX(SYSTEM$WAIT(30)) FROM t);
                RETURN w;
            END""");
        theEngineIsGivenUpFor(direct, "BEGIN RETURN (SELECT MAX(SYSTEM$WAIT(30)) FROM t); END");
        theEngineIsGivenUpFor(direct, """
            BEGIN
                IF ((SELECT COUNT(*) FROM t WHERE SYSTEM$WAIT(30) IS NOT NULL) > 0) THEN
                    RETURN 'unreached';
                END IF;
                RETURN 'unreached too';
            END""");
        theEngineIsGivenUpFor(direct, """
            DECLARE n INT DEFAULT 0;
            BEGIN
                WHILE ((SELECT COUNT(*) FROM t WHERE SYSTEM$WAIT(30) IS NOT NULL) > 99) DO
                    n := n + 1;
                END WHILE;
                RETURN n;
            END""");
        // A value of several queries, of which the block reads one state: the wait is slept after the last.
        theEngineIsGivenUpFor(direct, """
            BEGIN
                LET both VARCHAR := (SELECT COUNT(*) FROM t) || SYSTEM$WAIT(30) || (SELECT COUNT(*) FROM u);
                RETURN both;
            END""");
        // Queries that read no relation hold nothing: the wait between them gives the engine up where it stands.
        final String[] waited = new String[1];
        final Thread waiting = sessions.sent(WAITER,
            "BEGIN LET both VARCHAR := (SELECT 1) || SYSTEM$WAIT(30) || (SELECT 2); RETURN both; END", waited);
        EngineSessions.awaitInside(waiting, "dev.frostlake.executor.SystemWait", waited);
        assertEquals(direct ? "0" : "Table MADE_MEANWHILE successfully created.",
            sessions.say(OTHER, "CREATE OR REPLACE TABLE made_meanwhile (x INT)"));
        waiting.interrupt();
        EngineSessions.join(waiting, "the waiting block was interrupted");
        assertEquals(CANCELED, waited[0]);
    }

    @Test
    public void aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaitsOverSessions()
            throws InterruptedException {
        aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaits(false, false);
    }

    @Test
    public void aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaitsOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaits(false, true);
    }

    @Test
    public void aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaitsOverConnections()
            throws InterruptedException {
        aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaits(true, false);
    }

    @Test
    public void aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaitsOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        aBlocksExpressionThatReadsRowsGivesTheEngineUpForItsWaits(true, true);
    }

    private void aProceduresQueryGivesTheEngineUpForItsWaits(final boolean direct, final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        theEngineIsGivenUpFor(direct, "CALL rows_waited_for()");
        theEngineIsGivenUpFor(direct, "SELECT id, w FROM TABLE(rows_waited_for())");
        theEngineIsGivenUpFor(direct, "BEGIN CALL rows_waited_for(); RETURN 'unreached'; END");
        // A query a handler sends through its session.
        assertEquals(direct ? "0" : "Function ROWS_READ_BY_HANDLER successfully created.", sessions.say(WAITER, """
            CREATE PROCEDURE rows_read_by_handler() RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = '17'
            PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'Reader.read' AS $$
            import com.snowflake.snowpark_java.Session;
            class Reader {
                public static String read(Session session) {
                    return session.sql("SELECT id, SYSTEM$WAIT(30) AS w FROM t").collect()[0].getString(1);
                }
            }
            $$"""));
        // The handler ends by the cancel of its statement, which the CALL reports with the handler's own trace.
        final String ended = canceledWhileTheEngineIsGivenUp(direct, "CALL rows_read_by_handler()");
        assertTrue(ended.startsWith("""
            REFUSED User Error Report:\s
            Java Stack Trace:
            net.snowflake.client.jdbc.SnowflakeSQLException: SQL execution canceled
            """), ended);
        assertTrue(ended.endsWith("\n in function ROWS_READ_BY_HANDLER with handler Reader.read"), ended);
        // Inside the block's own transaction the query reads the transaction's changes, and sleeps the same; the
        // cancel ends the block with its transaction open, which is what the block is then refused for.
        assertEquals("REFUSED Stored procedure execution error: Scoped transaction started in stored procedure is "
            + "incomplete and it was rolled back.", canceledWhileTheEngineIsGivenUp(direct, """
            BEGIN
                BEGIN TRANSACTION;
                INSERT INTO u VALUES (11);
                SELECT k, SYSTEM$WAIT(30) AS w FROM u;
                COMMIT;
                RETURN 'unreached';
            END"""));
        assertEquals("10", sessions.say(WAITER, "SELECT k FROM u ORDER BY k"));
    }

    @Test
    public void aProceduresQueryGivesTheEngineUpForItsWaitsOverSessions() throws InterruptedException {
        aProceduresQueryGivesTheEngineUpForItsWaits(false, false);
    }

    @Test
    public void aProceduresQueryGivesTheEngineUpForItsWaitsOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        aProceduresQueryGivesTheEngineUpForItsWaits(false, true);
    }

    @Test
    public void aProceduresQueryGivesTheEngineUpForItsWaitsOverConnections() throws InterruptedException {
        aProceduresQueryGivesTheEngineUpForItsWaits(true, false);
    }

    @Test
    public void aProceduresQueryGivesTheEngineUpForItsWaitsOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        aProceduresQueryGivesTheEngineUpForItsWaits(true, true);
    }

    private void aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaits(final boolean direct,
                                                                         final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        theEngineIsGivenUpFor(direct, "SELECT 1; SELECT id, SYSTEM$WAIT(30) AS w FROM t; SELECT 2");
        theEngineIsGivenUpFor(direct, "SELECT id, SYSTEM$WAIT(30) AS w FROM t; SELECT 2");
        theEngineIsGivenUpFor(direct, "SELECT 1; SELECT id, SYSTEM$WAIT(30) AS w FROM t");
        // A wait the request reaches through a view's body, which its own text does not show.
        theEngineIsGivenUpFor(direct, "SELECT 1; SELECT id, w FROM slowly; SELECT 2");
        // After a statement of the request that wrote.
        theEngineIsGivenUpFor(direct, "INSERT INTO u VALUES (6); SELECT id, SYSTEM$WAIT(30) AS w FROM t; SELECT 2");
        assertEquals("6 ;; 10", sessions.say(WAITER, "SELECT k FROM u ORDER BY k"));
    }

    @Test
    public void aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaitsOverSessions() throws InterruptedException {
        aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaits(false, false);
    }

    @Test
    public void aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaitsOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaits(false, true);
    }

    @Test
    public void aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaitsOverConnections()
            throws InterruptedException {
        aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaits(true, false);
    }

    @Test
    public void aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaitsOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        aQueryAmongSeveralStatementsGivesTheEngineUpForItsWaits(true, true);
    }

    /** What follows the wait runs holding what it needs, and nothing is left held once the request has ended. */
    private void theRequestGoesOnAfterItsWaits(final boolean direct, final boolean parallelWrites) {
        open(direct, parallelWrites);
        assertEquals("2 waited 1 milliseconds 2", sessions.say(WAITER, """
            DECLARE n INT; w VARCHAR; m INT;
            BEGIN
                SELECT COUNT(*), MAX(SYSTEM$WAIT(1, 'MILLISECONDS')) INTO :n, :w FROM t;
                INSERT INTO u VALUES (77);
                CREATE OR REPLACE TABLE made_after (x INT);
                m := (SELECT COUNT(*) FROM u WHERE SYSTEM$WAIT(1, 'MILLISECONDS') IS NOT NULL);
                RETURN n || ' ' || w || ' ' || m;
            END"""));
        assertEquals("1|waited 1 milliseconds ;; 2|waited 1 milliseconds", sessions.say(WAITER, """
            BEGIN
                LET r RESULTSET := (SELECT id, SYSTEM$WAIT(1, 'MILLISECONDS') FROM t ORDER BY id);
                RETURN TABLE(r);
            END"""));
        assertEquals("waited 1 milliseconds", sessions.say(WAITER, """
            DECLARE c CURSOR FOR SELECT SYSTEM$WAIT(1, 'MILLISECONDS') AS w FROM t ORDER BY id; w VARCHAR;
            BEGIN
                OPEN c;
                FETCH c INTO w;
                CLOSE c;
                RETURN w;
            END"""));
        // A statement that fails does not sleep first, and a handler of the block goes on.
        assertEquals("caught Division by zero", sessions.say(WAITER, """
            BEGIN
                SELECT SYSTEM$WAIT(30), 1 / (id - 1) FROM t;
                RETURN 'unreached';
            EXCEPTION WHEN OTHER THEN
                RETURN 'caught ' || SQLERRM;
            END"""));
        // The statement's timeout ends the sleep of a query a block runs.
        sessions.say(WAITER, "ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
        assertEquals("REFUSED Statement reached its statement or warehouse timeout of 1 second(s) and was canceled.",
            sessions.say(WAITER, "BEGIN SELECT id, SYSTEM$WAIT(30) FROM t; RETURN 'unreached'; END"));
        sessions.say(WAITER, "ALTER SESSION UNSET STATEMENT_TIMEOUT_IN_SECONDS");
        // Nothing of the engine stays with the session: both go on, each changing the catalog.
        assertEquals(direct ? "0" : "Table MADE_BY_OTHER successfully created.",
            sessions.say(OTHER, "CREATE TABLE made_by_other (x INT)"));
        assertEquals(direct ? "0" : "MADE_BY_OTHER successfully dropped.",
            sessions.say(WAITER, "DROP TABLE made_by_other"));
        assertEquals("10 ;; 77", sessions.say(OTHER, "SELECT k FROM u ORDER BY k"));
    }

    @Test
    public void theRequestGoesOnAfterItsWaitsOverSessions() {
        theRequestGoesOnAfterItsWaits(false, false);
    }

    @Test
    public void theRequestGoesOnAfterItsWaitsOverSessionsComputingBesideEachOther() {
        theRequestGoesOnAfterItsWaits(false, true);
    }

    @Test
    public void theRequestGoesOnAfterItsWaitsOverConnections() {
        theRequestGoesOnAfterItsWaits(true, false);
    }

    @Test
    public void theRequestGoesOnAfterItsWaitsOverConnectionsComputingBesideEachOther() {
        theRequestGoesOnAfterItsWaits(true, true);
    }
}
