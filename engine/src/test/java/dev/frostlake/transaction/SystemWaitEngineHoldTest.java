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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DatabaseDriver;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Where SYSTEM$WAIT gives the engine up. Inside a statement that goes on over rows it read - an UPDATE whose
 * expressions wait - it holds the engine: another session's statement runs before the waiting one or after it, never
 * between its read and its write, so neither change is lost. A query that reads no relation, and a CALL between two
 * statements of a block, gives the engine up for the wait, whichever way the request was judged: another session
 * creates a table meanwhile, and cancels the waiting statement.
 *
 * <p>Each case runs over the sessions of one concurrent engine and over two in-process connections.
 */
public class SystemWaitEngineHoldTest {

    private static final String WAITER = "waiter";
    private static final String OTHER = "other";
    private static final long LONG_WAIT_MILLIS = 60000L;
    private static final String CANCELED = "REFUSED SQL execution canceled";

    private static int engineSequence = 0;

    private ConcurrentDatabaseEngine concurrent;
    private SessionContext waiterSession;
    private SessionContext otherSession;
    private String engineName;
    private Connection waiterConnection;
    private Connection otherConnection;

    @BeforeEach
    public void open() throws SQLException {
        concurrent = new ConcurrentDatabaseEngine();
        waiterSession = concurrent.createSession();
        otherSession = concurrent.createSession();
        engineSequence++;
        engineName = "system_wait_engine_hold_" + engineSequence;
        waiterConnection = DriverManager.getConnection("jdbc:frostlake:direct:" + engineName);
        otherConnection = DriverManager.getConnection("jdbc:frostlake:direct:" + engineName);
        for (final boolean direct : new boolean[] {false, true}) {
            say(direct, WAITER, "CREATE DATABASE sw");
            say(direct, WAITER, "USE SCHEMA sw.PUBLIC");
            say(direct, OTHER, "USE SCHEMA sw.PUBLIC");
            say(direct, WAITER, "CREATE TABLE t (id INT, v INT, note VARCHAR)");
            say(direct, WAITER, "INSERT INTO t VALUES (1, 1, 'new')");
            say(direct, WAITER, "ALTER SESSION SET QUERY_TAG = 'waits'");
        }
    }

    @AfterEach
    public void close() throws SQLException {
        concurrent.shutdown();
        waiterConnection.close();
        otherConnection.close();
        final DatabaseEngine engine = DatabaseDriver.unregisterDirectEngine(engineName);
        if (engine != null) {
            engine.shutdown();
        }
    }

    /** Runs a statement in one session: its rows as {@code a|b ;; c}, or {@code REFUSED} and the refusal. */
    private String say(final boolean direct, final String side, final String sql) {
        final StringBuilder out = new StringBuilder();
        try {
            if (direct) {
                try (Statement statement = (WAITER.equals(side) ? waiterConnection : otherConnection)
                        .createStatement()) {
                    if (!statement.execute(sql)) {
                        return String.valueOf(statement.getUpdateCount());
                    }
                    final java.sql.ResultSet rows = statement.getResultSet();
                    while (rows.next()) {
                        out.append(out.length() == 0 ? "" : " ;; ");
                        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                            out.append(i == 1 ? "" : "|").append(rows.getString(i));
                        }
                    }
                    return out.toString();
                }
            }
            final ResultSet rows = concurrent.executeQuery(sql, WAITER.equals(side) ? waiterSession : otherSession);
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final SQLException | RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** Starts a statement on a thread of its own; its answer lands in {@code answered}. */
    private Thread sent(final boolean direct, final String side, final String sql, final String[] answered) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                answered[0] = say(direct, side, sql);
            }
        }, "system-wait-" + side);
        thread.start();
        return thread;
    }

    /** Returns once the thread's statement is inside SYSTEM$WAIT. */
    private static void awaitInsideWait(final Thread thread, final String[] answered) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LONG_WAIT_MILLIS);
        while (System.nanoTime() < deadline && thread.isAlive()) {
            for (final StackTraceElement frame : thread.getStackTrace()) {
                if ("dev.frostlake.executor.SystemWait".equals(frame.getClassName())) {
                    return;
                }
            }
            Thread.yield();
        }
        fail("the statement never waited: " + answered[0]);
    }

    private static void join(final Thread thread, final String what) throws InterruptedException {
        thread.join(LONG_WAIT_MILLIS);
        assertFalse(thread.isAlive(), what);
    }

    private void anUpdateThatWaitsLosesNoOtherUpdate(final boolean direct) throws InterruptedException {
        final String[] waited = new String[1];
        final String[] added = new String[1];
        final Thread waiting = sent(direct, WAITER, "UPDATE t SET v = v + 1, note = SYSTEM$WAIT(1)", waited);
        awaitInsideWait(waiting, waited);
        final Thread adding = sent(direct, OTHER, "UPDATE t SET v = v + 10", added);
        join(waiting, "the waiting UPDATE ended");
        join(adding, "the other UPDATE ended");
        assertFalse(String.valueOf(waited[0]).startsWith("REFUSED"), waited[0]);
        assertFalse(String.valueOf(added[0]).startsWith("REFUSED"), added[0]);
        assertEquals("1|12|waited 1 seconds", say(direct, OTHER, "SELECT id, v, note FROM t"));
    }

    @Test
    public void anUpdateThatWaitsLosesNoOtherUpdateOverSessions() throws InterruptedException {
        anUpdateThatWaitsLosesNoOtherUpdate(false);
    }

    @Test
    public void anUpdateThatWaitsLosesNoOtherUpdateOverConnections() throws InterruptedException {
        anUpdateThatWaitsLosesNoOtherUpdate(true);
    }

    /**
     * A query another session sends while the statement waits is answered once the statement has ended: it reads
     * what the statement wrote.
     */
    private void theOtherSessionReadsWhatTheWaitingStatementWrote(final boolean direct, final String waitingSql,
                                                                  final String readSql, final String expected)
            throws InterruptedException {
        final String[] waited = new String[1];
        final Thread waiting = sent(direct, WAITER, waitingSql, waited);
        awaitInsideWait(waiting, waited);
        assertEquals(expected, say(direct, OTHER, readSql));
        join(waiting, "the waiting statement ended");
        assertFalse(String.valueOf(waited[0]).startsWith("REFUSED"), waited[0]);
    }

    private void everyStatementOverRowsHoldsTheEngine(final boolean direct) throws InterruptedException {
        say(direct, WAITER, "CREATE TABLE copied (v INT, w VARCHAR)");
        theOtherSessionReadsWhatTheWaitingStatementWrote(direct,
            "INSERT INTO copied SELECT v, SYSTEM$WAIT(1) FROM t", "SELECT v, w FROM copied", "1|waited 1 seconds");
        theOtherSessionReadsWhatTheWaitingStatementWrote(direct, """
            MERGE INTO t USING (SELECT 1 AS id) s ON t.id = s.id
            WHEN MATCHED THEN UPDATE SET v = v + 1, note = SYSTEM$WAIT(1)""",
            "SELECT v, note FROM t", "2|waited 1 seconds");
        say(direct, WAITER, """
            CREATE PROCEDURE waits_in_update() RETURNS VARCHAR LANGUAGE SQL AS $$
            BEGIN
                UPDATE t SET v = v + 1, note = SYSTEM$WAIT(1, 'SECONDS');
                RETURN 'done';
            END $$""");
        theOtherSessionReadsWhatTheWaitingStatementWrote(direct, "CALL waits_in_update()",
            "SELECT v, note FROM t", "3|waited 1 seconds");
        theOtherSessionReadsWhatTheWaitingStatementWrote(direct,
            "DELETE FROM t WHERE SYSTEM$WAIT(1) IS NOT NULL", "SELECT COUNT(*) FROM t", "0");
    }

    @Test
    public void everyStatementOverRowsHoldsTheEngineOverSessions() throws InterruptedException {
        everyStatementOverRowsHoldsTheEngine(false);
    }

    @Test
    public void everyStatementOverRowsHoldsTheEngineOverConnections() throws InterruptedException {
        everyStatementOverRowsHoldsTheEngine(true);
    }

    /** While the statement waits another session takes the engine alone, then lists the statement and cancels it. */
    private void theEngineIsGivenUpFor(final boolean direct, final String sql) throws InterruptedException {
        final String[] waited = new String[1];
        final Thread waiting = sent(direct, WAITER, sql, waited);
        awaitInsideWait(waiting, waited);
        assertEquals(direct ? "0" : "Table MADE_MEANWHILE successfully created.",
            say(direct, OTHER, "CREATE TABLE made_meanwhile (x INT)"));
        final String running = say(direct, OTHER, """
            SELECT query_id FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY())
            WHERE execution_status = 'RUNNING' AND query_tag = 'waits' ORDER BY start_time LIMIT 1""");
        assertTrue(running.matches("[0-9a-f-]{36}"), "the waiting statement is listed RUNNING: " + running
            + ", and answered " + waited[0]);
        assertEquals("query [" + running + "] terminated.",
            say(direct, OTHER, "SELECT SYSTEM$CANCEL_QUERY('" + running + "')"));
        join(waiting, "the waiting statement was canceled");
        assertEquals(CANCELED, waited[0]);
    }

    @Test
    public void aQueryThatOnlyWaitsGivesTheEngineUpOverSessions() throws InterruptedException {
        theEngineIsGivenUpFor(false, "SELECT SYSTEM$WAIT(25)");
    }

    @Test
    public void aQueryThatOnlyWaitsGivesTheEngineUpOverConnections() throws InterruptedException {
        theEngineIsGivenUpFor(true, "SELECT SYSTEM$WAIT(25)");
    }

    @Test
    public void aCallOfTheWaitGivesTheEngineUpOverSessions() throws InterruptedException {
        theEngineIsGivenUpFor(false, "CALL SYSTEM$WAIT(25)");
    }

    @Test
    public void aCallOfTheWaitGivesTheEngineUpOverConnections() throws InterruptedException {
        theEngineIsGivenUpFor(true, "CALL SYSTEM$WAIT(25)");
    }

    private static final String BLOCK = """
        BEGIN
            UPDATE t SET v = v + 1;
            CALL SYSTEM$WAIT(25);
            RETURN 'unreached';
        END""";

    @Test
    public void aBlockGivesTheEngineUpBetweenItsStatementsOverSessions() throws InterruptedException {
        theEngineIsGivenUpFor(false, BLOCK);
        // The block's UPDATE, a statement of its own, committed before the wait.
        assertEquals("2", say(false, OTHER, "SELECT v FROM t"));
    }

    @Test
    public void aBlockGivesTheEngineUpBetweenItsStatementsOverConnections() throws InterruptedException {
        theEngineIsGivenUpFor(true, BLOCK);
        assertEquals("2", say(true, OTHER, "SELECT v FROM t"));
    }
}
