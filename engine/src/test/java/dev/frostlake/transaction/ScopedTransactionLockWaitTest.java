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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DatabaseDriver;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A procedure called inside its caller's transaction begins a transaction of its own, and the caller's goes on only
 * once the procedure has ended. While a statement of the procedure's transaction waits for another session's lock the
 * caller's transaction waits with it: a session that holds that lock and asks for one the caller's transaction holds
 * closes a deadlock, and the most recent waiter is refused once the detection time has passed. And an abort of the
 * procedure's transaction while it waits ends the procedure's statement and leaves the caller's transaction the
 * session's, open, with what it wrote and the locks it holds.
 *
 * <p>The detection time is the engine's configuration, so the class is embedded-only: each case runs over three
 * sessions of one concurrent engine and over three in-process connections to one engine.
 */
public class ScopedTransactionLockWaitTest {

    private static final String CALLER = "caller";
    private static final String HOLDER = "holder";
    private static final String OTHER = "other";
    private static final long LONG_WAIT_MILLIS = 60000L;
    private static final String DONE = "Statement executed successfully.";
    private static final String DEADLOCK = " in transaction <TXN> and this lock has not yet been released.\n"
        + "Your statement '<QID>' was aborted because a deadlock with this lock was detected.";

    private static int engineSequence = 0;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine concurrent;
    private final Map<String, SessionContext> sessions = new LinkedHashMap<String, SessionContext>();
    private String engineName;
    private final Map<String, Connection> connections = new LinkedHashMap<String, Connection>();

    /** Opens the three sessions: in-process connections to one engine, or sessions of one concurrent engine. */
    private void open(final boolean direct) throws SQLException {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_TRANSACTION_DEADLOCK_DETECTION_SECONDS, "0");
        if (direct) {
            engineSequence++;
            engineName = "scoped_transaction_lock_wait_" + engineSequence;
            engine = new DatabaseEngine(config);
            DatabaseDriver.registerDirectEngine(engineName, engine);
            for (final String side : new String[] {CALLER, HOLDER, OTHER}) {
                connections.put(side, DriverManager.getConnection("jdbc:frostlake:direct:" + engineName));
            }
        } else {
            concurrent = new ConcurrentDatabaseEngine(config);
            engine = concurrent.getEngine();
            for (final String side : new String[] {CALLER, HOLDER, OTHER}) {
                sessions.put(side, concurrent.createSession());
            }
        }
        say(CALLER, "CREATE DATABASE st");
        for (final String side : new String[] {CALLER, HOLDER, OTHER}) {
            say(side, "USE SCHEMA st.PUBLIC");
            say(side, "ALTER SESSION SET LOCK_TIMEOUT = 120");
        }
        say(CALLER, "CREATE TABLE a (x INT)");
        say(CALLER, "CREATE TABLE b (x INT)");
        say(CALLER, "INSERT INTO a VALUES (1)");
        say(CALLER, "INSERT INTO b VALUES (1)");
        say(CALLER, """
            CREATE PROCEDURE writes_b() RETURNS VARCHAR LANGUAGE SQL AS $$
            BEGIN
                BEGIN TRANSACTION;
                UPDATE b SET x = 3;
                COMMIT;
                RETURN 'done';
            END $$""");
        say(CALLER, """
            CREATE PROCEDURE writes_b_caught() RETURNS VARCHAR LANGUAGE SQL AS $$
            BEGIN
                BEGIN TRANSACTION;
                UPDATE b SET x = 3;
                COMMIT;
                RETURN 'done';
            EXCEPTION WHEN OTHER THEN
                RETURN 'caught';
            END $$""");
        say(CALLER, """
            CREATE PROCEDURE writes_b_rolls_back() RETURNS VARCHAR LANGUAGE SQL AS $$
            BEGIN
                BEGIN TRANSACTION;
                UPDATE b SET x = 3;
                COMMIT;
                RETURN 'done';
            EXCEPTION WHEN OTHER THEN
                LET failed VARCHAR := SQLCODE || '|' || SQLSTATE;
                ROLLBACK;
                RETURN 'rolled back after ' || failed;
            END $$""");
    }

    @AfterEach
    public void close() throws SQLException {
        if (engine == null) {
            return;
        }
        say(CALLER, "ROLLBACK");
        say(HOLDER, "ROLLBACK");
        if (concurrent != null) {
            concurrent.shutdown();
            return;
        }
        for (final Connection connection : connections.values()) {
            connection.close();
        }
        DatabaseDriver.unregisterDirectEngine(engineName);
        engine.shutdown();
    }

    /** Runs a statement in one session: its rows as {@code a|b ;; c}, or {@code REFUSED} and the masked refusal. */
    private String say(final String side, final String sql) {
        final StringBuilder out = new StringBuilder();
        try {
            if (concurrent == null) {
                try (Statement statement = connections.get(side).createStatement()) {
                    if (!statement.execute(sql)) {
                        return DONE;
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
            final ResultSet rows = concurrent.executeQuery(sql, sessions.get(side));
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final SQLException | RuntimeException refused) {
            return "REFUSED " + mask(String.valueOf(refused.getMessage()));
        }
    }

    /** A statement whose answer differs by transport ran: it was not refused. */
    private static void assertRan(final String answer) {
        assertFalse(answer == null || answer.startsWith("REFUSED"), String.valueOf(answer));
    }

    private static String mask(final String text) {
        return text.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<QID>")
            .replaceAll("\\b\\d{19}\\b", "<TXN>");
    }

    /** Starts a statement on a thread of its own; its answer lands in {@code answered}. */
    private Thread sent(final String side, final String sql, final String[] answered) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                answered[0] = say(side, sql);
            }
        }, "scoped-" + side);
        thread.start();
        return thread;
    }

    /** The transaction whose statement waits for a table's lock, once one does; null when the thread ends first. */
    private Transaction awaitWaitingFor(final String table, final Thread thread) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LONG_WAIT_MILLIS);
        while (System.nanoTime() < deadline && thread.isAlive()) {
            for (final Transaction open : engine.getTransactionManager().getActiveTransactions()) {
                final String waitingFor = open.getWaitingFor();
                if (waitingFor != null && waitingFor.endsWith("." + table)) {
                    return open;
                }
            }
            Thread.yield();
        }
        return null;
    }

    private void join(final Thread thread, final String what) throws InterruptedException {
        thread.join(LONG_WAIT_MILLIS);
        assertFalse(thread.isAlive(), what);
    }

    /** The caller holds A and its procedure's own transaction waits for B, which the holder's transaction holds. */
    private Thread callerWaitsInItsProcedure(final String call, final String[] answered) {
        say(CALLER, "BEGIN");
        say(HOLDER, "BEGIN");
        assertRan(say(CALLER, "UPDATE a SET x = 2"));
        assertRan(say(HOLDER, "UPDATE b SET x = 2"));
        final Thread calling = sent(CALLER, call, answered);
        assertNotNull(awaitWaitingFor("B", calling), "the procedure's UPDATE waits for the holder: " + answered[0]);
        return calling;
    }

    @Test
    public void aHolderThatAsksForTheCallersTableClosesADeadlockOverSessions() throws Exception {
        aHolderThatAsksForTheCallersTableClosesADeadlock(false);
    }

    @Test
    public void aHolderThatAsksForTheCallersTableClosesADeadlockOverConnections() throws Exception {
        aHolderThatAsksForTheCallersTableClosesADeadlock(true);
    }

    private void aHolderThatAsksForTheCallersTableClosesADeadlock(final boolean direct) throws Exception {
        open(direct);
        final String[] answered = new String[1];
        final Thread calling = callerWaitsInItsProcedure("CALL writes_b()", answered);
        final String holding = say(HOLDER, "SELECT CURRENT_TRANSACTION()");
        assertEquals("REFUSED Statement '<QID>' has locked table 'A'" + DEADLOCK, say(HOLDER, "UPDATE a SET x = 9"));
        // The refused statement's transaction stays open, and the procedure waits on until it ends.
        assertEquals(holding, say(HOLDER, "SELECT CURRENT_TRANSACTION()"));
        assertTrue(calling.isAlive(), "the procedure's statement waits on");
        say(HOLDER, "COMMIT");
        join(calling, "the procedure went on once the holder had committed");
        assertEquals("done", answered[0]);
        assertRan(say(CALLER, "COMMIT"));
        assertEquals("2", say(OTHER, "SELECT x FROM a"));
        assertEquals("3", say(OTHER, "SELECT x FROM b"));
    }

    @Test
    public void aProcedureThatAsksLastIsTheOneRefusedOverSessions() throws Exception {
        aProcedureThatAsksLastIsTheOneRefused(false);
    }

    @Test
    public void aProcedureThatAsksLastIsTheOneRefusedOverConnections() throws Exception {
        aProcedureThatAsksLastIsTheOneRefused(true);
    }

    private void aProcedureThatAsksLastIsTheOneRefused(final boolean direct) throws Exception {
        open(direct);
        say(CALLER, "BEGIN");
        say(HOLDER, "BEGIN");
        assertRan(say(CALLER, "UPDATE a SET x = 2"));
        assertRan(say(HOLDER, "UPDATE b SET x = 2"));
        final String outer = say(CALLER, "SELECT CURRENT_TRANSACTION()");
        final String[] answered = new String[1];
        final Thread holding = sent(HOLDER, "UPDATE a SET x = 9", answered);
        assertNotNull(awaitWaitingFor("A", holding), "the holder's UPDATE waits for the caller: " + answered[0]);
        // The procedure's own transaction waits for the holder, which waits for the caller's: the procedure's
        // statement began waiting last.
        assertEquals("rolled back after 628|40P01", say(CALLER, "CALL writes_b_rolls_back()"));
        // The procedure's transaction is over, and the caller's is the session's again with what it wrote.
        assertEquals(outer, say(CALLER, "SELECT CURRENT_TRANSACTION()"));
        assertEquals("2", say(CALLER, "SELECT x FROM a"));
        assertTrue(holding.isAlive(), "the older waiter waits on");
        assertRan(say(CALLER, "COMMIT"));
        join(holding, "the holder went on once the caller had committed");
        assertRan(answered[0]);
        say(HOLDER, "COMMIT");
        assertEquals("9", say(OTHER, "SELECT x FROM a"));
        assertEquals("2", say(OTHER, "SELECT x FROM b"));
    }

    /** Aborts the procedure's own transaction from a third session while its UPDATE waits. */
    private String abortTheProceduresTransaction(final String call, final String[] answered)
            throws InterruptedException {
        say(CALLER, "BEGIN");
        say(HOLDER, "BEGIN");
        assertRan(say(CALLER, "UPDATE a SET x = 2"));
        assertRan(say(HOLDER, "UPDATE b SET x = 2"));
        final String outer = say(CALLER, "SELECT CURRENT_TRANSACTION()");
        final Thread calling = sent(CALLER, call, answered);
        final Transaction inner = awaitWaitingFor("B", calling);
        assertNotNull(inner, "the procedure's UPDATE waits for the holder: " + answered[0]);
        assertFalse(outer.equals(String.valueOf(inner.getPublicId())), "the procedure waits in its own transaction");
        assertEquals("Aborted transaction id: <TXN>",
            mask(say(OTHER, "SELECT SYSTEM$ABORT_TRANSACTION(" + inner.getPublicId() + ")")));
        join(calling, "the procedure's statement ended with its transaction");
        return outer;
    }

    /** The caller's transaction is the session's, holds what it wrote and its lock, and commits. */
    private void assertTheCallersTransactionGoesOn(final String outer) throws InterruptedException {
        assertEquals(outer, say(CALLER, "SELECT CURRENT_TRANSACTION()"));
        assertEquals("2", say(CALLER, "SELECT x FROM a"));
        assertRan(say(CALLER, "INSERT INTO a VALUES (5)"));
        say(HOLDER, "ROLLBACK");
        // The lock on A is still the caller's: another session's UPDATE waits for its COMMIT.
        final String[] waited = new String[1];
        final Thread waiting = sent(OTHER, "UPDATE a SET x = x + 10", waited);
        assertNotNull(awaitWaitingFor("A", waiting), "another session waits for the caller's lock: " + waited[0]);
        assertRan(say(CALLER, "COMMIT"));
        join(waiting, "the waiting UPDATE ran once the caller had committed");
        assertRan(waited[0]);
        assertEquals("12 ;; 15", say(OTHER, "SELECT x FROM a ORDER BY x"));
        assertEquals("1", say(OTHER, "SELECT x FROM b"));
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(),
            "no transaction is left open");
    }

    @Test
    public void anAbortOfTheProceduresTransactionLeavesTheCallersOpenOverSessions() throws Exception {
        anAbortOfTheProceduresTransactionLeavesTheCallersOpen(false);
    }

    @Test
    public void anAbortOfTheProceduresTransactionLeavesTheCallersOpenOverConnections() throws Exception {
        anAbortOfTheProceduresTransactionLeavesTheCallersOpen(true);
    }

    private void anAbortOfTheProceduresTransactionLeavesTheCallersOpen(final boolean direct) throws Exception {
        open(direct);
        final String[] answered = new String[1];
        final String outer = abortTheProceduresTransaction("CALL writes_b()", answered);
        assertTrue(answered[0].startsWith("REFUSED ") && answered[0].contains("Transaction '<QID>', id '<TXN>', was"
            + " aborted by user '") && answered[0].contains("'. SQL   execution canceled."), answered[0]);
        assertTheCallersTransactionGoesOn(outer);
    }

    @Test
    public void aHandlerThatReturnsLeavesTheCallersOpenOverSessions() throws Exception {
        aHandlerThatReturnsLeavesTheCallersOpen(false);
    }

    @Test
    public void aHandlerThatReturnsLeavesTheCallersOpenOverConnections() throws Exception {
        aHandlerThatReturnsLeavesTheCallersOpen(true);
    }

    private void aHandlerThatReturnsLeavesTheCallersOpen(final boolean direct) throws Exception {
        open(direct);
        final String[] answered = new String[1];
        final String outer = abortTheProceduresTransaction("CALL writes_b_caught()", answered);
        assertEquals("caught", answered[0]);
        assertTheCallersTransactionGoesOn(outer);
    }

    @Test
    public void aHandlerThatRollsBackLeavesTheCallersOpenOverSessions() throws Exception {
        aHandlerThatRollsBackLeavesTheCallersOpen(false);
    }

    @Test
    public void aHandlerThatRollsBackLeavesTheCallersOpenOverConnections() throws Exception {
        aHandlerThatRollsBackLeavesTheCallersOpen(true);
    }

    private void aHandlerThatRollsBackLeavesTheCallersOpen(final boolean direct) throws Exception {
        open(direct);
        final String[] answered = new String[1];
        final String outer = abortTheProceduresTransaction("CALL writes_b_rolls_back()", answered);
        assertTrue(String.valueOf(answered[0]).startsWith("rolled back after "), answered[0]);
        assertTheCallersTransactionGoesOn(outer);
    }
}
