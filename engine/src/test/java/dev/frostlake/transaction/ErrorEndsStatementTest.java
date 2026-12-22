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
import dev.frostlake.executor.udf.HandlerStateFactory;
import dev.frostlake.executor.udf.StatementHandlerStates;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.http.SessionContext;
import dev.frostlake.types.NumericType;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement an Error ends that is no failure of SQL - a class that is not there - is undone as a failed one, and the
 * session keeps its open transaction with the work before it.
 */
public class ErrorEndsStatementTest {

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
        engine.getEngine().getFunctionRegistry().register(new BuiltInFunction("UNLINKED", NumericType.INTEGER) {
            @Override
            public Object evaluate(final List<Object> args) {
                throw new NoClassDefFoundError("gone/Away");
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
        engine.execute("INSERT INTO t VALUES (1)", session);
    }

    private void fails(final String sql) {
        assertEquals("gone/Away", assertThrows(NoClassDefFoundError.class, new Executable() {
            @Override
            public void execute() {
                engine.execute(sql, session);
            }
        }).getMessage());
        // Nor is anything kept on the thread for a statement that ran inside the one that ended.
        assertNull(StatementHandlerStates.state("routine", "UTC", new HandlerStateFactory() {
            @Override
            public AutoCloseable create() {
                return new AutoCloseable() {
                    @Override
                    public void close() {
                    }
                };
            }
        }), sql);
    }

    private void otherSessionChanges(final String rowsAfter) {
        assertTrue(engine.getEngine().getTransactionManager().getActiveTransactions().isEmpty());
        final SessionContext other = engine.createSession();
        engine.execute("ALTER SESSION SET LOCK_TIMEOUT = 1", other);
        engine.execute("UPDATE d.public.t SET k = k + 10", other);
        assertEquals(rowsAfter, String.valueOf(engine.executeQuery(
            "SELECT LISTAGG(k, ',') WITHIN GROUP (ORDER BY k) FROM d.public.t", other).getRows().get(0).getValue(0)));
    }

    private void anAutocommitStatement(final boolean beside) {
        start(beside);
        fails("INSERT INTO t SELECT UNLINKED(k) FROM t");
        otherSessionChanges("11");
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
        engine.execute("INSERT INTO t VALUES (2)", session);
        fails("INSERT INTO t SELECT UNLINKED(k) FROM t");
        assertTrue(session.isInTransaction());
        engine.execute("COMMIT", session);
        otherSessionChanges("11,12");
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
        fails("INSERT INTO t VALUES (2); INSERT INTO t SELECT UNLINKED(k) FROM t");
        otherSessionChanges("11,12");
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
