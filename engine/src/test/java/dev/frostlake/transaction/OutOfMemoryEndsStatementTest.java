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
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.http.SessionContext;
import dev.frostlake.types.NumericType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement that runs the heap out fails as a statement: it is refused in words that say so, what it changed is
 * undone, its locks are let go, and the session - its open transaction with the work before it included - and every
 * other session go on. The heap is not filled here: a function of the statement throws the Error an allocation that
 * failed would throw, where the statement would meet it.
 */
public class OutOfMemoryEndsStatementTest {

    private static final String REFUSAL = "SQL execution error: the statement ran out of memory. Set "
        + "query.memory.limitMb to refuse such a statement before the heap is full.";

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;

    @AfterEach
    public void tearDown() {
        engine.shutdown();
    }

    private void start(final boolean beside) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(beside));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        engine.getEngine().getFunctionRegistry().register(new BuiltInFunction("EXHAUST", NumericType.INTEGER) {
            @Override
            public Object evaluate(final List<Object> args) {
                if (Integer.valueOf(2).equals(((Number) args.get(0)).intValue())) {
                    throw new OutOfMemoryError("Java heap space");
                }
                return args.get(0);
            }

            @Override
            public int getMinArgCount() {
                return 1;
            }

            @Override
            public int getMaxArgCount() {
                return 1;
            }
        });
        session = engine.createSession();
        engine.execute("CREATE DATABASE d", session);
        engine.execute("USE d.PUBLIC", session);
        engine.execute("ALTER SESSION SET MULTI_STATEMENT_COUNT = 0", session);
        engine.execute("CREATE TABLE t (k INT)", session);
        engine.execute("INSERT INTO t VALUES (1), (2), (3)", session);
    }

    private void runsOut(final String sql) {
        assertEquals(REFUSAL, assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql, session);
            }
        }).getMessage(), sql);
    }

    private String rows(final SessionContext reader) {
        return String.valueOf(engine.executeQuery(
            "SELECT LISTAGG(k, ',') WITHIN GROUP (ORDER BY k) FROM d.public.t", reader).getRows().get(0).getValue(0));
    }

    /** Another session changes the table at once: the statement that failed holds no lock of it. */
    private void otherSessionChanges(final String rowsAfter) {
        assertTrue(engine.getEngine().getTransactionManager().getActiveTransactions().isEmpty());
        final SessionContext other = engine.createSession();
        engine.execute("ALTER SESSION SET LOCK_TIMEOUT = 1", other);
        engine.execute("UPDATE d.public.t SET k = k + 10", other);
        assertEquals(rowsAfter, rows(other));
    }

    private void anAutocommitStatement(final boolean beside) {
        start(beside);
        // The first row is changed before the second runs the heap out: the change is undone.
        runsOut("UPDATE t SET k = EXHAUST(k) + 100");
        runsOut("INSERT INTO t SELECT EXHAUST(k) + 100 FROM t ORDER BY k");
        runsOut("SELECT EXHAUST(k) FROM t ORDER BY k");
        runsOut("CREATE TABLE u AS SELECT EXHAUST(k) AS k FROM t");
        assertEquals("1,2,3", rows(session));
        assertEquals(0, engine.executeQuery("SHOW TABLES LIKE 'U' IN d.public", session).getRows().size());
        assertFalse(session.isInTransaction());
        // The session runs its next statement, and so does everyone else.
        engine.execute("INSERT INTO t VALUES (4)", session);
        otherSessionChanges("11,12,13,14");
    }

    @Test
    public void anAutocommitStatementOneRequestAtATime() {
        anAutocommitStatement(false);
    }

    @Test
    public void anAutocommitStatementBesideOthers() {
        anAutocommitStatement(true);
    }

    private void aStatementOfATransaction(final boolean beside) {
        start(beside);
        engine.execute("BEGIN", session);
        engine.execute("INSERT INTO t VALUES (4)", session);
        runsOut("UPDATE t SET k = EXHAUST(k) + 100");
        // The transaction is the session's still, with the work before the statement that failed.
        assertTrue(session.isInTransaction());
        assertEquals("1,2,3,4", rows(session));
        engine.execute("COMMIT", session);
        otherSessionChanges("11,12,13,14");
    }

    @Test
    public void aStatementOfATransactionOneRequestAtATime() {
        aStatementOfATransaction(false);
    }

    @Test
    public void aStatementOfATransactionBesideOthers() {
        aStatementOfATransaction(true);
    }

    private void theLastOfARequestOfSeveral(final boolean beside) {
        start(beside);
        runsOut("INSERT INTO t VALUES (4); UPDATE t SET k = EXHAUST(k) + 100");
        // The statement before it stands, as before any statement that fails.
        otherSessionChanges("11,12,13,14");
    }

    @Test
    public void theLastOfARequestOfSeveralOneRequestAtATime() {
        theLastOfARequestOfSeveral(false);
    }

    @Test
    public void theLastOfARequestOfSeveralBesideOthers() {
        theLastOfARequestOfSeveral(true);
    }
}
