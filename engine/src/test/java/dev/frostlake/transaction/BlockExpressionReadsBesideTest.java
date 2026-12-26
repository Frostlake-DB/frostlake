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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A block's own expression that reads a query reads without holding the engine's data
 * ({@code concurrency.parallelWrites}): another session's statement applies its changes while the expression is
 * evaluated. Where a table the expression read was written meanwhile it is evaluated again, so it answers what an
 * expression begun after that write would - all of it, where more than one of its parts reads a query: the parts
 * of one expression read one state of each table. The other session acts from inside a function the subquery calls.
 */
public class BlockExpressionReadsBesideTest {

    private static final long PATIENCE_SECONDS = 10;

    private static ConcurrentDatabaseEngine shared;
    private static SessionContext other;
    private static String otherStatement;
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static volatile boolean applied;

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    /** What the query's function does on its first call: another session runs its statement, to the end. */
    public static int poke(final int value) {
        if (CALLS.getAndIncrement() == 0) {
            final Thread acting = new Thread(new Runnable() {
                @Override
                public void run() {
                    shared.execute(otherStatement, other);
                }
            });
            acting.start();
            try {
                acting.join(TimeUnit.SECONDS.toMillis(PATIENCE_SECONDS));
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            applied = !acting.isAlive();
        }
        return value;
    }

    @BeforeEach
    public void setUp() {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, "true");
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        shared = engine;
        CALLS.set(0);
        applied = false;
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("CREATE TABLE u (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2)", session);
        engine.execute("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ "
            + "class P { "
            + "public static int f(int x) { return dev.frostlake.transaction.BlockExpressionReadsBesideTest.poke(x); "
            + "} } $$", session);
        other = engine.createSession();
        engine.execute("USE d.PUBLIC", other);
    }

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private long number(final SessionContext in, final String sql) {
        return ((Number) engine.executeQuery(sql, in).getRows().get(0).getValues().get(0)).longValue();
    }

    @Test
    public void aStatementAppliesToAnotherTableWhileAnAssignmentReads() {
        otherStatement = "INSERT INTO u VALUES (7)";
        engine.execute("CREATE PROCEDURE work() RETURNS INT LANGUAGE SQL AS 'DECLARE s INT; BEGIN "
            + "s := (SELECT SUM(poke(k)) FROM t); RETURN s; END'", session);

        final long sum = number(session, "CALL work()");

        assertTrue(applied, "the other session's statement applied while the expression was evaluated");
        assertEquals(3L, sum);
        assertEquals(2, CALLS.get(), "the expression was evaluated once: it read nothing the statement wrote");
        assertEquals(1L, number(session, "SELECT COUNT(*) FROM u"));
    }

    @Test
    public void anExpressionWhoseTableWasWrittenMeanwhileIsEvaluatedAgain() {
        otherStatement = "INSERT INTO t VALUES (10)";
        engine.execute("CREATE PROCEDURE work() RETURNS INT LANGUAGE SQL AS 'BEGIN "
            + "LET s INT := (SELECT SUM(poke(k)) FROM t) + (SELECT COUNT(*) FROM t); RETURN s; END'", session);

        final long sum = number(session, "CALL work()");

        assertTrue(applied, "the other session's statement applied while the expression was evaluated");
        assertEquals(16L, sum, "both subqueries of the second evaluation read the other session's row");
        assertEquals(5, CALLS.get(), "the subquery ran over two rows, then again over three");
    }

    @Test
    public void theQueriesOfOneExpressionAreReadAgainTogether() {
        // The other session's row lands while the second query reads: the first had read the table without it.
        otherStatement = "INSERT INTO t VALUES (10)";
        engine.execute("CREATE PROCEDURE work() RETURNS VARCHAR LANGUAGE SQL AS 'BEGIN "
            + "LET both VARCHAR := (SELECT COUNT(*) FROM t) || '':'' || (SELECT COUNT(poke(k)) FROM t); "
            + "RETURN both; END'", session);

        final Object both = engine.executeQuery("CALL work()", session).getRows().get(0).getValues().get(0);

        assertTrue(applied, "the other session's statement applied while the expression was evaluated");
        assertEquals("3:3", both, "both queries of the second evaluation read the other session's row");
        assertEquals(5, CALLS.get(), "the second query ran over two rows, then again over three");
    }

    @Test
    public void theQueriesOfOneReturnedValueAreReadAgainTogether() {
        otherStatement = "INSERT INTO t VALUES (10)";

        final long both = number(session,
            "BEGIN RETURN (SELECT COUNT(*) FROM t) * 10 + (SELECT COUNT(poke(k)) FROM t); END");

        assertTrue(applied, "the other session's statement applied while the expression was evaluated");
        assertEquals(33L, both, "both queries of the second evaluation read the other session's row");
        assertEquals(5, CALLS.get());
    }

    @Test
    public void theQueriesOfOneConditionAreReadAgainTogether() {
        otherStatement = "INSERT INTO t VALUES (10)";

        final long answer = number(session, "BEGIN IF ((SELECT COUNT(*) FROM t) = 2 "
            + "AND (SELECT COUNT(poke(k)) FROM t) = 3) THEN RETURN 23; ELSE RETURN 33; END IF; END");

        assertTrue(applied, "the other session's statement applied while the condition was evaluated");
        assertEquals(33L, answer, "the condition was read again from its first query, over the other session's row");
        assertEquals(2, CALLS.get(), "read again, the first query decides the condition: the second does not run");
    }

    @Test
    public void aConditionOfAnAnonymousBlockReadsTheSameWay() {
        otherStatement = "INSERT INTO t VALUES (10)";

        final long answer = number(session, "BEGIN IF ((SELECT SUM(poke(k)) FROM t) = 13) THEN RETURN 1; "
            + "ELSE RETURN 0; END IF; END");

        assertTrue(applied, "the other session's statement applied while the condition was evaluated");
        assertEquals(1L, answer, "the condition was evaluated again over the other session's row");
        assertEquals(5, CALLS.get());
    }

    @Test
    public void anExpressionInATransactionTheProcedureOpensReadsItsOwnChanges() {
        otherStatement = "INSERT INTO t VALUES (10)";
        engine.execute("CREATE PROCEDURE work() RETURNS INT LANGUAGE SQL AS 'DECLARE s INT; BEGIN "
            + "BEGIN TRANSACTION; INSERT INTO t VALUES (3); DELETE FROM t WHERE k = 1; "
            + "s := (SELECT SUM(poke(k)) FROM t); COMMIT; RETURN s; END'", session);

        final long sum = number(session, "CALL work()");

        assertTrue(applied, "the other session's statement applied while the expression was evaluated");
        assertEquals(15L, sum, "the second evaluation read the other session's row and the transaction's changes");
        assertEquals(15L, number(other, "SELECT SUM(k) FROM t"));
    }
}
