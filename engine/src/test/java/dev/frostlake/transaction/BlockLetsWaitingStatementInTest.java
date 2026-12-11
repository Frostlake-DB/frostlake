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
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A block that turns on statements it runs itself, assignments and a loop's condition, lets another session's
 * statement in between two of them ({@code concurrency.parallelWrites}). Each block here waits for a row the other
 * session inserts, by reading for it in an expression, up to a bound of turns: where the other statement were kept
 * out for as long as the block turns, the block would end at its bound.
 */
public class BlockLetsWaitingStatementInTest {

    private static final long BOUND = 20000;
    private static final long PATIENCE_SECONDS = 120;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private SessionContext other;
    private Thread acting;
    private volatile RuntimeException failure;

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE signal (k INT)", session);
        engine.execute("CREATE TABLE u (k INT)", session);
        other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.execute(sql, in).getResultSets().get(0).getRows().get(0).getValues().get(0))
            .longValue();
    }

    /** The other session waits for the block's first row, then inserts into another table and into the one read. */
    private void otherSessionAnswersTheSignal() {
        acting = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (number(other, "SELECT COUNT(*) FROM signal") < 1) {
                        Thread.yield();
                    }
                    engine.execute("INSERT INTO u VALUES (7)", other);
                    engine.execute("INSERT INTO signal VALUES (2)", other);
                } catch (final RuntimeException thrown) {
                    failure = thrown;
                }
            }
        });
        acting.start();
    }

    private void otherSessionEnded() throws InterruptedException {
        acting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
        assertFalse(acting.isAlive(), "the other session's statements ended");
        assertEquals(null, failure, "the other session's statements ran");
        assertEquals(1L, number(session, "SELECT COUNT(*) FROM u"));
        assertEquals(2L, number(session, "SELECT COUNT(*) FROM signal"));
    }

    @Test
    public void aLoopOfAssignmentsUnderAConditionThatReads() throws InterruptedException {
        engine.execute("CREATE PROCEDURE spin() RETURNS INT LANGUAGE SQL AS 'DECLARE waited INT DEFAULT 0; BEGIN "
            + "INSERT INTO signal VALUES (1); "
            + "WHILE ((SELECT COUNT(*) FROM signal) < 2 AND waited < " + BOUND + ") DO waited := waited + 1; "
            + "END WHILE; RETURN waited; END'", session);
        otherSessionAnswersTheSignal();

        final long waited = number(session, "CALL spin()");

        assertTrue(waited < BOUND, "the loop ended on the other session's row, not at its bound: " + waited);
        otherSessionEnded();
    }

    @Test
    public void aLoopThatReadsInAnAssignment() throws InterruptedException {
        engine.execute("CREATE PROCEDURE spin() RETURNS INT LANGUAGE SQL AS 'DECLARE waited INT DEFAULT 0; "
            + "seen INT DEFAULT 0; BEGIN INSERT INTO signal VALUES (1); "
            + "LOOP seen := (SELECT COUNT(*) FROM signal); "
            + "IF (seen >= 2 OR waited >= " + BOUND + ") THEN BREAK; END IF; waited := waited + 1; END LOOP; "
            + "RETURN waited; END'", session);
        otherSessionAnswersTheSignal();

        final long waited = number(session, "CALL spin()");

        assertTrue(waited < BOUND, "the loop ended on the other session's row, not at its bound: " + waited);
        otherSessionEnded();
    }

    @Test
    public void anAnonymousBlock() throws InterruptedException {
        engine.execute("INSERT INTO signal VALUES (1)", session);
        otherSessionAnswersTheSignal();

        final long waited = number(session, "DECLARE waited INT DEFAULT 0; BEGIN "
            + "WHILE ((SELECT COUNT(*) FROM signal) < 2 AND waited < " + BOUND + ") DO waited := waited + 1; "
            + "END WHILE; RETURN waited; END");

        assertTrue(waited < BOUND, "the loop ended on the other session's row, not at its bound: " + waited);
        otherSessionEnded();
    }

    @Test
    public void aLoopInsideATransactionTheProcedureOpens() throws InterruptedException {
        engine.execute("CREATE TABLE own (k INT)", session);
        engine.execute("CREATE PROCEDURE spin() RETURNS INT LANGUAGE SQL AS 'DECLARE waited INT DEFAULT 0; BEGIN "
            + "INSERT INTO signal VALUES (1); BEGIN TRANSACTION; INSERT INTO own VALUES (1); "
            + "WHILE ((SELECT COUNT(*) FROM signal) < 2 AND waited < " + BOUND + ") DO waited := waited + 1; "
            + "END WHILE; COMMIT; RETURN waited; END'", session);
        otherSessionAnswersTheSignal();

        final long waited = number(session, "CALL spin()");

        assertTrue(waited < BOUND, "the loop ended on the other session's row, not at its bound: " + waited);
        otherSessionEnded();
        assertEquals(1L, number(other, "SELECT COUNT(*) FROM own"));
    }
}
