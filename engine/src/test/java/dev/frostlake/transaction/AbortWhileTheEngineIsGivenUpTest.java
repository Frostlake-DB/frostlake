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

/**
 * An abort of a transaction that lands while its request holds nothing of the engine is the request's as soon as it
 * holds the engine again. A statement that waited for another session's lock, found it free and was taking the
 * engine back when SYSTEM$ABORT_TRANSACTION ended its transaction ends as one aborted while it waited: it ran again
 * into the dead transaction, answered its count and lost the change. A block that gave the engine up in a wait
 * between two statements runs none after the abort, and a COMMIT in it fails as the COMMIT of an aborted transaction
 * does. Over the sessions of a concurrent engine and over in-process connections, with sessions computing beside
 * each other and one at a time.
 */
public class AbortWhileTheEngineIsGivenUpTest {

    private static final int HOLDER = 0;
    private static final int WAITER = 1;
    private static final int OTHER = 2;
    private static final String LOCK_WAIT = "dev.frostlake.transaction.TableLockWait";
    private static final String WAIT = "dev.frostlake.executor.SystemWait";
    private static final String IGNORED = "REFUSED Your transaction was aborted. All statements will be ignored until"
        + " you issue a COMMIT or a ROLLBACK.";

    private static volatile CountDownLatch holderEnded = new CountDownLatch(1);
    private static volatile CountDownLatch waiterAsksForTheEngine = new CountDownLatch(1);

    private EngineSessions sessions;

    /** Called by the aborting procedure between its two aborts, holding the engine alone. */
    public static void betweenTheAborts() throws InterruptedException {
        holderEnded.countDown();
        waiterAsksForTheEngine.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS);
    }

    @AfterEach
    public void close() throws SQLException {
        waiterAsksForTheEngine.countDown();
        if (sessions != null) {
            sessions.close();
        }
    }

    /** An answer with the transaction's name, which is its own for each one, masked. */
    private static String named(final String answer) {
        return String.valueOf(answer)
            .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<NAME>");
    }

    private void open(final boolean direct, final boolean parallelWrites) {
        holderEnded = new CountDownLatch(1);
        waiterAsksForTheEngine = new CountDownLatch(1);
        sessions = new EngineSessions(direct, parallelWrites);
        sessions.say(HOLDER, "CREATE DATABASE d");
        sessions.sayAll("USE SCHEMA d.PUBLIC");
        sessions.say(HOLDER, "CREATE TABLE t (id INT, v INT)");
        sessions.say(HOLDER, "INSERT INTO t VALUES (1, 1)");
        sessions.say(HOLDER, "CREATE TABLE u (id INT, v INT)");
        sessions.say(HOLDER, "INSERT INTO u VALUES (1, 1)");
        sessions.say(OTHER, """
            CREATE PROCEDURE aborts_both(first VARCHAR, second VARCHAR) RETURNS VARCHAR LANGUAGE JAVA
            RUNTIME_VERSION = '11' PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run'
            EXECUTE AS CALLER AS $$
            import com.snowflake.snowpark_java.Session;
            class H {
                public String run(final Session s, final String first, final String second) throws Exception {
                    s.sql("SELECT SYSTEM$ABORT_TRANSACTION(" + first + ")").collect();
                    dev.frostlake.transaction.AbortWhileTheEngineIsGivenUpTest.betweenTheAborts();
                    s.sql("SELECT SYSTEM$ABORT_TRANSACTION(" + second + ")").collect();
                    return "aborted both";
                }
            }
            $$""");
    }

    private void anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatement(final boolean direct,
                                                                         final boolean parallelWrites)
            throws InterruptedException {
        open(direct, parallelWrites);
        sessions.say(HOLDER, "BEGIN");
        sessions.say(HOLDER, "UPDATE t SET v = 100");
        sessions.say(WAITER, "BEGIN");
        sessions.say(WAITER, "UPDATE u SET v = 5");
        final String holding = sessions.say(HOLDER, "SELECT CURRENT_TRANSACTION()");
        final String waitingIn = sessions.say(WAITER, "SELECT CURRENT_TRANSACTION()");
        final String user = sessions.say(OTHER, "SELECT CURRENT_USER()");
        final String[] answered = new String[1];
        final Thread waiting = sessions.sent(WAITER, "UPDATE t SET v = v + 10", answered);
        EngineSessions.awaitInside(waiting, LOCK_WAIT, answered);
        // The other session ends the holder and keeps the engine: the waiter finds the lock free and asks for the
        // engine, and only then is its own transaction aborted.
        final String[] aborted = new String[1];
        final Thread aborting = sessions.sent(OTHER, "CALL aborts_both('" + holding + "', '" + waitingIn + "')",
            aborted);
        assertTrue(holderEnded.await(EngineSessions.LONG_WAIT_MILLIS, TimeUnit.MILLISECONDS),
            "the holder was aborted: " + aborted[0]);
        EngineSessions.awaitInsideMethod(waiting, "dev.frostlake.EngineAccess", "reacquire", answered);
        waiterAsksForTheEngine.countDown();
        EngineSessions.join(aborting, "the aborting procedure ended");
        assertEquals("aborted both", aborted[0]);
        EngineSessions.join(waiting, "the waiting UPDATE ended");
        assertEquals("REFUSED Transaction '<NAME>', id '" + waitingIn + "', was aborted by user '" + user
            + "'. SQL   execution canceled.", named(answered[0]));
        assertEquals(IGNORED, sessions.say(WAITER, "SELECT 1"));
        assertEquals("REFUSED COMMIT failed. Your transaction '<NAME>', id '" + waitingIn
            + "', was already aborted. \n", named(sessions.say(WAITER, "COMMIT")));
        assertEquals("1|1", sessions.say(OTHER, "SELECT id, v FROM t"));
        assertEquals("1|1", sessions.say(OTHER, "SELECT id, v FROM u"));
        sessions.say(HOLDER, "ROLLBACK");
        assertEquals("", sessions.say(OTHER, "SHOW TRANSACTIONS IN ACCOUNT"));
    }

    @Test
    public void anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatementOverSessions() throws InterruptedException {
        anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatement(false, false);
    }

    @Test
    public void anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatementOverSessionsComputingBesideEachOther()
            throws InterruptedException {
        anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatement(false, true);
    }

    @Test
    public void anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatementOverConnections()
            throws InterruptedException {
        anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatement(true, false);
    }

    @Test
    public void anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatementOverConnectionsComputingBesideEachOther()
            throws InterruptedException {
        anAbortWhileTheWaiterTakesTheEngineBackEndsItsStatement(true, true);
    }

    /** A block inside its session's transaction waits between two statements; the abort lands during the wait. */
    private void aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(final boolean direct,
                                                                         final boolean parallelWrites,
                                                                         final String afterTheWait,
                                                                         final String expected)
            throws InterruptedException {
        open(direct, parallelWrites);
        sessions.say(WAITER, "BEGIN");
        sessions.say(WAITER, "UPDATE u SET v = 5");
        final String waitingIn = sessions.say(WAITER, "SELECT CURRENT_TRANSACTION()");
        final String[] answered = new String[1];
        final Thread waiting = sessions.sent(WAITER, """
            BEGIN
                CALL SYSTEM$WAIT(2);
                %s;
                RETURN 'went on';
            END""".formatted(afterTheWait), answered);
        EngineSessions.awaitInside(waiting, WAIT, answered);
        assertEquals("Aborted transaction id: " + waitingIn,
            sessions.say(OTHER, "SELECT SYSTEM$ABORT_TRANSACTION(" + waitingIn + ")"));
        EngineSessions.join(waiting, "the block ended");
        assertEquals(expected.replace("<TXN>", waitingIn), named(answered[0]));
        assertEquals("1|1", sessions.say(OTHER, "SELECT id, v FROM t"));
        assertEquals("1|1", sessions.say(OTHER, "SELECT id, v FROM u"));
        sessions.say(WAITER, "ROLLBACK");
        assertEquals("1", sessions.say(WAITER, "SELECT 1"));
        assertEquals("", sessions.say(OTHER, "SHOW TRANSACTIONS IN ACCOUNT"));
    }

    private void aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(final boolean direct,
                                                                         final boolean parallelWrites)
            throws InterruptedException, SQLException {
        aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(direct, parallelWrites, "UPDATE t SET v = v + 10",
            "REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 3 at position 4 : Your transaction was "
            + "aborted. All statements will be ignored until you issue a COMMIT or a ROLLBACK.");
        sessions.close();
        aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(direct, parallelWrites, "COMMIT",
            "REFUSED Uncaught exception of type 'STATEMENT_ERROR' on line 3 at position 4 : COMMIT failed. Your "
            + "transaction '<NAME>', id '<TXN>', was already aborted. \n");
    }

    @Test
    public void aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaitedOverSessions()
            throws InterruptedException, SQLException {
        aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(false, false);
    }

    @Test
    public void aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaitedOverSessionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(false, true);
    }

    @Test
    public void aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaitedOverConnections()
            throws InterruptedException, SQLException {
        aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(true, false);
    }

    @Test
    public void aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaitedOverConnectionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        aBlockRunsNoStatementAfterAnAbortThatCameWhileItWaited(true, true);
    }
}
