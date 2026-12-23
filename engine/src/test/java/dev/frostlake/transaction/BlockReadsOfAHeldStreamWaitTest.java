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
 * What a block reads outside a query statement of its own - a subquery of an expression, a cursor's query as it
 * opens - waits for a stream another session's transaction holds as a query statement does, and is refused in the
 * same words when it may not wait: it answered the engine's own note of the lock, which a handler could take for a
 * failure of the block. So does a statement that names the stream through a variable. Where the block began the
 * transaction itself and runs beside other sessions, the wait holds nothing the holder's COMMIT needs: the COMMIT
 * runs at once, and the block reads on. Over the sessions of a concurrent engine and over in-process connections,
 * with sessions computing beside each other and one at a time.
 */
public class BlockReadsOfAHeldStreamWaitTest {

    private static final String LOCK_WAIT = "dev.frostlake.transaction.TableLockWait";

    private static final String NOT_ALLOWED = "Statement '<QID>' has locked stream 'S4' in transaction <TXN> and this "
        + "lock has not yet been released.\nYour statement '<QID>' was aborted because waiting for this lock is "
        + "currently not allowed.";

    private EngineSessions pair;

    @AfterEach
    public void close() throws SQLException {
        if (pair != null) {
            pair.close();
        }
    }

    /** One session holds the stream; the other has the timeout given. */
    private void open(final boolean direct, final boolean parallelWrites, final int lockTimeout) {
        pair = new EngineSessions(direct, parallelWrites);
        pair.say(0, "CREATE DATABASE d");
        pair.sayAll("USE SCHEMA d.PUBLIC");
        pair.say(0, "CREATE TABLE t4 (id INT)");
        pair.say(0, "CREATE STREAM s4 ON TABLE t4");
        pair.say(0, "INSERT INTO t4 VALUES (1)");
        pair.say(0, "BEGIN");
        assertEquals("1", pair.say(0, "SELECT id FROM s4"));
        pair.say(1, "ALTER SESSION SET LOCK_TIMEOUT = " + lockTimeout);
    }

    private String masked(final String answer) {
        return answer.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<QID>")
            .replaceAll("\\b\\d{19}\\b", "<TXN>");
    }

    private void refused(final String place, final String block) {
        assertEquals("REFUSED Uncaught exception of type " + place + " : " + NOT_ALLOWED, masked(pair.say(1, block)),
            block);
    }

    private void everyReadIsRefusedAsAQueryIs(final boolean direct, final boolean parallelWrites)
            throws SQLException {
        open(direct, parallelWrites, 0);
        pair.say(1, "BEGIN");
        assertEquals("REFUSED " + NOT_ALLOWED, masked(pair.say(1, "SELECT COUNT(*) FROM s4")));
        refused("'EXPRESSION_ERROR' on line 1 at position 19",
            "BEGIN LET n INT := (SELECT COUNT(*) FROM s4); RETURN n; END");
        refused("'EXPRESSION_ERROR' on line 1 at position 10",
            "BEGIN IF ((SELECT COUNT(*) FROM s4) > 0) THEN RETURN 'some'; END IF; RETURN 'none'; END");
        refused("'EXPRESSION_ERROR' on line 1 at position 13", "BEGIN RETURN (SELECT COUNT(*) FROM s4); END");
        refused("'EXPRESSION_ERROR' on line 1 at position 22",
            "DECLARE n INT DEFAULT (SELECT COUNT(*) FROM s4); BEGIN RETURN n; END");
        refused("'EXPRESSION_ERROR' on line 1 at position 38", """
            DECLARE n INT DEFAULT 0; BEGIN WHILE ((SELECT COUNT(*) FROM s4) > 5) DO n := n + 1; END WHILE; \
            RETURN n; END""");
        refused("'EXPRESSION_ERROR' on line 1 at position 36",
            "DECLARE n INT DEFAULT 0; BEGIN n := (SELECT COUNT(*) FROM s4); RETURN n; END");
        refused("'EXPRESSION_ERROR' on line 1 at position 11", """
            BEGIN CASE (SELECT COUNT(*) FROM s4) WHEN 1 THEN RETURN 'one'; ELSE RETURN 'other'; END CASE; END""");
        refused("'STATEMENT_ERROR' on line 1 at position 53",
            "DECLARE c CURSOR FOR SELECT id FROM s4; n INT; BEGIN OPEN c; FETCH c INTO n; RETURN n; END");
        refused("'STATEMENT_ERROR' on line 1 at position 46", """
            DECLARE n INT; nm VARCHAR DEFAULT 's4'; BEGIN SELECT COUNT(*) INTO :n FROM IDENTIFIER(:nm); \
            RETURN n; END""");
        // A handler reads the refusal a query statement's would give it.
        assertEquals("caught " + NOT_ALLOWED, masked(pair.say(1, """
            BEGIN LET n INT := (SELECT COUNT(*) FROM s4); RETURN n;
            EXCEPTION WHEN OTHER THEN RETURN 'caught ' || SQLERRM; END""")));
        assertEquals("caught " + NOT_ALLOWED, masked(pair.say(1, """
            DECLARE c CURSOR FOR SELECT id FROM s4; BEGIN OPEN c; RETURN 'opened';
            EXCEPTION WHEN OTHER THEN RETURN 'caught ' || SQLERRM; END""")));
        // The session's transaction stays open through each refusal, and reads the stream once the holder ends.
        pair.say(0, "COMMIT");
        assertEquals("1", pair.say(1, "BEGIN LET n INT := (SELECT COUNT(*) FROM s4); RETURN n; END"));
        assertEquals("1", pair.say(1,
            "DECLARE c CURSOR FOR SELECT id FROM s4; n INT; BEGIN OPEN c; FETCH c INTO n; RETURN n; END"));
        pair.say(1, "COMMIT");
        pair.close();
        pair = null;
    }

    @Test
    public void everyReadIsRefusedAsAQueryIsOverSessions() throws SQLException {
        everyReadIsRefusedAsAQueryIs(false, false);
    }

    @Test
    public void everyReadIsRefusedAsAQueryIsOverSessionsComputingBesideEachOther() throws SQLException {
        everyReadIsRefusedAsAQueryIs(false, true);
    }

    @Test
    public void everyReadIsRefusedAsAQueryIsOverConnections() throws SQLException {
        everyReadIsRefusedAsAQueryIs(true, false);
    }

    @Test
    public void everyReadIsRefusedAsAQueryIsOverConnectionsComputingBesideEachOther() throws SQLException {
        everyReadIsRefusedAsAQueryIs(true, true);
    }

    /**
     * The block waits for the holder, whose COMMIT - sent while the block waits - runs, and then reads the stream.
     * A wait that kept the COMMIT out would end refused once the block's timeout had passed.
     */
    private void waitsAndReads(final boolean direct, final boolean parallelWrites, final String block)
            throws InterruptedException, SQLException {
        open(direct, parallelWrites, 30);
        final String[] answered = new String[1];
        final Thread waiting = pair.sent(1, block, answered);
        EngineSessions.awaitInside(waiting, LOCK_WAIT, answered);
        pair.say(0, "COMMIT");
        EngineSessions.join(waiting, "the waiting block ended");
        assertEquals("1", answered[0], block);
        assertEquals("", pair.say(0, "SHOW TRANSACTIONS"));
        pair.close();
        pair = null;
    }

    private void everyReadWaitsForTheHolder(final boolean direct, final boolean parallelWrites)
            throws InterruptedException, SQLException {
        waitsAndReads(direct, parallelWrites,
            "BEGIN BEGIN TRANSACTION; LET n INT := (SELECT COUNT(*) FROM s4); COMMIT; RETURN n; END");
        waitsAndReads(direct, parallelWrites, """
            DECLARE n INT DEFAULT 0;
            BEGIN
                BEGIN TRANSACTION;
                IF ((SELECT COUNT(*) FROM s4) > 0) THEN n := 1; END IF;
                COMMIT;
                RETURN n;
            END""");
        waitsAndReads(direct, parallelWrites, """
            DECLARE c CURSOR FOR SELECT id FROM s4; n INT;
            BEGIN BEGIN TRANSACTION; OPEN c; FETCH c INTO n; COMMIT; RETURN n; END""");
        waitsAndReads(direct, parallelWrites,
            "DECLARE n INT; BEGIN BEGIN TRANSACTION; SELECT COUNT(*) INTO :n FROM s4; COMMIT; RETURN n; END");
        waitsAndReads(direct, parallelWrites, """
            DECLARE n INT; nm VARCHAR DEFAULT 's4';
            BEGIN BEGIN TRANSACTION; SELECT COUNT(*) INTO :n FROM IDENTIFIER(:nm); COMMIT; RETURN n; END""");
        waitsAndReads(direct, parallelWrites, """
            DECLARE nm VARCHAR DEFAULT 's4';
            BEGIN
                BEGIN TRANSACTION;
                LET rs RESULTSET := (SELECT COUNT(*) AS n FROM IDENTIFIER(:nm));
                COMMIT;
                RETURN TABLE(rs);
            END""");
    }

    @Test
    public void everyReadWaitsForTheHolderOverSessions() throws InterruptedException, SQLException {
        everyReadWaitsForTheHolder(false, false);
    }

    @Test
    public void everyReadWaitsForTheHolderOverSessionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        everyReadWaitsForTheHolder(false, true);
    }

    @Test
    public void everyReadWaitsForTheHolderOverConnections() throws InterruptedException, SQLException {
        everyReadWaitsForTheHolder(true, false);
    }

    @Test
    public void everyReadWaitsForTheHolderOverConnectionsComputingBesideEachOther()
            throws InterruptedException, SQLException {
        everyReadWaitsForTheHolder(true, true);
    }
}
