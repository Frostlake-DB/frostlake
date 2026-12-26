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

/**
 * A statement whose thread is interrupted while it waits in SYSTEM$WAIT ends as a canceled one does, as a statement
 * interrupted while it waits for a table lock: it does not answer that it waited, and nothing after the wait runs -
 * an UPDATE whose expression waits changes no row, a block does not go on to its next statement. Over the sessions
 * of a concurrent engine and over in-process connections, with sessions computing beside each other and one at a
 * time.
 */
public class SystemWaitInterruptedTest {

    private static final String WAIT = "dev.frostlake.executor.SystemWait";
    private static final String CANCELED = "REFUSED SQL execution canceled";

    private EngineSessions pair;

    @AfterEach
    public void close() throws SQLException {
        if (pair != null) {
            pair.close();
        }
    }

    private void open(final boolean direct, final boolean parallelWrites) {
        pair = new EngineSessions(direct, parallelWrites);
        pair.say(0, "CREATE DATABASE sw");
        pair.sayAll("USE SCHEMA sw.PUBLIC");
        pair.say(0, "CREATE TABLE t (id INT, v INT, note VARCHAR)");
        pair.say(0, "INSERT INTO t VALUES (1, 1, 'new')");
    }

    private void interrupted(final String sql) throws InterruptedException {
        interrupted(sql, WAIT);
    }

    private void interrupted(final String sql, final String sleepsIn) throws InterruptedException {
        final String[] answered = new String[1];
        final Thread waiting = pair.sent(0, sql, answered);
        EngineSessions.awaitInside(waiting, sleepsIn, answered);
        waiting.interrupt();
        EngineSessions.join(waiting, "the interrupted statement ended");
        assertEquals(CANCELED, answered[0], sql);
    }

    private void everyInterruptedWaitEndsItsStatement(final boolean direct, final boolean parallelWrites)
            throws InterruptedException, SQLException {
        open(direct, parallelWrites);
        interrupted("SELECT SYSTEM$WAIT(30)");
        interrupted("CALL SYSTEM$WAIT(30)");
        // A query over rows sleeps its waits once it has its rows.
        interrupted("SELECT SYSTEM$WAIT(30) FROM t", "dev.frostlake.executor.DeferredWaits");
        interrupted("UPDATE t SET v = v + 1, note = SYSTEM$WAIT(30)");
        assertEquals("1|1|new", pair.say(1, "SELECT id, v, note FROM t"));
        interrupted("""
            BEGIN
                CALL SYSTEM$WAIT(30);
                INSERT INTO t VALUES (2, 2, 'after the wait');
                RETURN 'unreached';
            END""");
        interrupted("""
            BEGIN
                IF (SYSTEM$WAIT(30) IS NOT NULL) THEN
                    INSERT INTO t VALUES (3, 3, 'after the wait');
                END IF;
                RETURN 'unreached';
            END""");
        assertEquals("1|1|new", pair.say(1, "SELECT id, v, note FROM t"));
        // A timeout that ends an UPDATE inside its wait is the statement's too, not a failure of the column's value.
        pair.say(0, "ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
        assertEquals("REFUSED Statement reached its statement or warehouse timeout of 1 second(s) and was canceled.",
            pair.say(0, "UPDATE t SET v = v + 1, note = SYSTEM$WAIT(30)"));
        pair.say(0, "ALTER SESSION UNSET STATEMENT_TIMEOUT_IN_SECONDS");
        assertEquals("1|1|new", pair.say(1, "SELECT id, v, note FROM t"));
        // The session goes on.
        assertEquals("waited 0 seconds", pair.say(0, "SELECT SYSTEM$WAIT(0)"));
        pair.close();
        pair = null;
    }

    @Test
    public void overSessions() throws InterruptedException, SQLException {
        everyInterruptedWaitEndsItsStatement(false, false);
    }

    @Test
    public void overSessionsComputingBesideEachOther() throws InterruptedException, SQLException {
        everyInterruptedWaitEndsItsStatement(false, true);
    }

    @Test
    public void overConnections() throws InterruptedException, SQLException {
        everyInterruptedWaitEndsItsStatement(true, false);
    }

    @Test
    public void overConnectionsComputingBesideEachOther() throws InterruptedException, SQLException {
        everyInterruptedWaitEndsItsStatement(true, true);
    }
}
