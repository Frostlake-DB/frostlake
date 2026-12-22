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
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A statement whose failure an exception handler catches loses its own changes, all of them, and nothing else: what
 * the session, the block or a procedure wrote before it stays, committed or in the open transaction. Each case runs
 * where a session's statements take turns, where they write in parallel, and where DML applies at once.
 */
public class CaughtFailureUndoesItsStatementTest {

    /** An INSERT whose second row a NOT NULL column refuses. */
    private static final String HALF_INSERT = "INSERT INTO nn SELECT v FROM src ORDER BY k;";

    /** An UPDATE whose last row divides by zero. */
    private static final String HALF_UPDATE = "UPDATE num SET v = 100 / (v - 3);";

    private ConcurrentDatabaseEngine engine;
    private SessionContext session;
    private SessionContext other;

    private void start(final boolean parallelWrites, final boolean deferredApply) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        properties.setProperty(EngineConfig.PROP_TRANSACTION_DEFERRED_APPLY, String.valueOf(deferredApply));
        engine = new ConcurrentDatabaseEngine(new EngineConfig(properties));
        session = engine.createSession();
        other = engine.createSession();
        run("CREATE DATABASE d");
        run("USE d.PUBLIC");
        engine.execute("USE d.PUBLIC", other);
        run("CREATE TABLE t (a INT)");
        run("CREATE TABLE nn (a INT NOT NULL)");
        run("CREATE TABLE src (k INT, v INT)");
        run("INSERT INTO src VALUES (1, 10), (2, NULL)");
        run("CREATE TABLE num (v INT)");
        run("INSERT INTO num VALUES (1), (2), (3)");
    }

    @AfterEach
    public void tearDown() {
        if (engine != null) {
            engine.shutdown();
        }
    }

    private void run(final String sql) {
        engine.execute(sql, session);
    }

    private String answer(final String sql) {
        return String.valueOf(engine.executeQuery(sql, session).getRows().get(0).getValue(0));
    }

    private String rows(final String table) {
        return rows(table, session);
    }

    private String rows(final String table, final SessionContext reader) {
        final StringBuilder text = new StringBuilder();
        for (final Row row : engine.executeQuery("SELECT * FROM " + table + " ORDER BY 1", reader).getRows()) {
            text.append(text.length() > 0 ? "," : "").append(row.getValue(0));
        }
        return text.toString();
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void theSessionsUncommittedRowsStay(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        run("INSERT INTO t VALUES (1)");
        assertEquals("caught", answer("BEGIN LET x INT := 1/0; EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        assertEquals("1", rows("t"));
        assertEquals("caught", answer("BEGIN SELECT * FROM no_such; EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        run("COMMIT");
        assertEquals("1", rows("t", other));
        run("INSERT INTO t VALUES (2)");
        assertEquals("caught", answer("BEGIN SELECT 1/0; EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        run("ROLLBACK");
        assertEquals("1", rows("t"));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aFailedStatementLosesItsOwnRowsAlone(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        run("INSERT INTO nn VALUES (1)");
        assertEquals("2", answer("BEGIN INSERT INTO nn VALUES (2); " + HALF_INSERT
            + " EXCEPTION WHEN OTHER THEN RETURN (SELECT COUNT(*) FROM nn); END"));
        assertEquals("1,2", rows("nn"));
        assertEquals("caught", answer("BEGIN IF (TRUE) THEN INSERT INTO nn VALUES (3); " + HALF_UPDATE
            + " END IF; EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        run("COMMIT");
        assertEquals("1,2,3", rows("nn", other));
        assertEquals("1,2,3", rows("num", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void underAutocommitTheHandlerFindsNoneOfTheFailedStatement(final boolean parallelWrites,
                                                                       final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        assertEquals("0", answer("BEGIN " + HALF_INSERT
            + " EXCEPTION WHEN OTHER THEN RETURN (SELECT COUNT(*) FROM nn); END"));
        assertEquals("", rows("nn", other));
        assertEquals("1", answer("BEGIN IF (TRUE) THEN INSERT INTO nn VALUES (1); " + HALF_INSERT
            + " END IF; EXCEPTION WHEN OTHER THEN RETURN (SELECT COUNT(*) FROM nn); END"));
        assertEquals("1", rows("nn", other));
        assertEquals("caught", answer("BEGIN " + HALF_UPDATE + " EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        assertEquals("1,2,3", rows("num", other));
        assertEquals("done", answer("BEGIN " + HALF_INSERT + " INSERT INTO nn VALUES (2); RETURN 'done';"
            + " EXCEPTION WHEN OTHER CONTINUE THEN NULL; END"));
        assertEquals("1,2", rows("nn", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void anExplicitTransactionKeepsWhatRanBefore(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("BEGIN TRANSACTION");
        run("INSERT INTO nn VALUES (1)");
        assertEquals("2", answer("BEGIN INSERT INTO nn VALUES (2); " + HALF_INSERT
            + " EXCEPTION WHEN OTHER THEN RETURN (SELECT COUNT(*) FROM nn); END"));
        assertEquals("1,2", rows("nn"));
        if (deferredApply) {
            // Where DML applies at once, an open transaction's rows are in the table already.
            assertEquals("", rows("nn", other));
        }
        run("COMMIT");
        assertEquals("1,2", rows("nn", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aCalledProcedureAndANestedBlockUndoTheirStatementAlone(final boolean parallelWrites,
                                                                      final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE PROCEDURE catches() RETURNS VARCHAR LANGUAGE SQL AS $$ BEGIN INSERT INTO nn VALUES (5); "
            + HALF_INSERT + " EXCEPTION WHEN OTHER THEN RETURN 'caught'; END $$");
        run("CREATE PROCEDURE fails() RETURNS VARCHAR LANGUAGE SQL AS $$ BEGIN INSERT INTO nn VALUES (6); "
            + HALF_INSERT + " RETURN 'done'; END $$");
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        run("INSERT INTO nn VALUES (1)");
        assertEquals("caught", answer("CALL catches()"));
        assertEquals("1,5", rows("nn"));
        assertEquals("caught", answer("BEGIN CALL fails(); EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        assertEquals("1,5,6", rows("nn"));
        assertEquals("outer", answer("BEGIN BEGIN INSERT INTO nn VALUES (7); " + HALF_INSERT
            + " EXCEPTION WHEN OTHER THEN RAISE; END; EXCEPTION WHEN OTHER THEN RETURN 'outer'; END"));
        assertEquals("1,5,6,7", rows("nn"));
        run("ROLLBACK");
        assertEquals("", rows("nn"));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aBlockHoldingTheOnlyTransactionCommitsWhatDidNotFail(final boolean parallelWrites,
                                                                    final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        // The first write of the block fails: its transaction is open and the block's, whatever the handler does.
        assertScopeLeftOpen("BEGIN " + HALF_INSERT + " EXCEPTION WHEN OTHER THEN RETURN 'caught'; END");
        assertEquals("true", answer("SELECT CURRENT_TRANSACTION() IS NULL"));
        assertEquals("", rows("nn"));
        assertEquals("ended", answer("BEGIN " + HALF_INSERT + " EXCEPTION WHEN OTHER THEN COMMIT; RETURN 'ended'; END"));
        assertEquals("", rows("nn", other));
        // One refused while it compiles began no transaction.
        assertEquals("caught", answer("BEGIN INSERT INTO nn SELECT no_such; EXCEPTION WHEN OTHER THEN RETURN 'caught';"
            + " END"));
        assertEquals("caught", answer("BEGIN IF (TRUE) THEN INSERT INTO nn VALUES (1); SELECT 1/0; END IF;"
            + " EXCEPTION WHEN OTHER THEN " + "COMMIT; RETURN 'caught'; END"));
        assertEquals("1", rows("nn", other));
        assertScopeLeftOpen("BEGIN INSERT INTO nn VALUES (2); SELECT 1/0; EXCEPTION WHEN OTHER THEN RETURN 'caught';"
            + " END");
        assertEquals("1", rows("nn"));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true", "false,false"})
    public void aSessionsFirstWriteThatFailsOverItsRowsLeavesTheTransactionOpen(final boolean parallelWrites,
                                                                              final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        assertRefused("INSERT INTO no_such VALUES (1)");
        assertEquals("true", answer("SELECT CURRENT_TRANSACTION() IS NULL"));
        assertRefused("SELECT 1/0");
        assertEquals("true", answer("SELECT CURRENT_TRANSACTION() IS NULL"));
        assertRefused(HALF_INSERT.replace(";", ""));
        assertEquals("false", answer("SELECT CURRENT_TRANSACTION() IS NULL"));
        assertEquals("", rows("nn"));
        run("INSERT INTO nn VALUES (8)");
        run("COMMIT");
        assertEquals("8", rows("nn", other));
    }

    private void assertRefused(final String sql) {
        assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                run(sql);
            }
        }, sql);
    }

    private void assertScopeLeftOpen(final String block) {
        final RuntimeException refused = assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                run(block);
            }
        });
        assertEquals("Stored procedure execution error: Scoped transaction started in stored procedure is incomplete"
            + " and it was rolled back.", refused.getMessage());
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true"})
    public void aStreamAFailedStatementReadIsNotConsumed(final boolean parallelWrites, final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE STREAM st ON TABLE src");
        run("INSERT INTO src VALUES (3, 30), (4, NULL)");
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        run("INSERT INTO t VALUES (1)");
        assertEquals("caught", answer("BEGIN INSERT INTO nn SELECT v FROM st ORDER BY k;"
            + " EXCEPTION WHEN OTHER THEN RETURN 'caught'; END"));
        run("COMMIT");
        assertEquals("2", answer("SELECT COUNT(*) FROM st"));
        assertEquals("1", rows("t", other));
        assertEquals("", rows("nn", other));
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,true"})
    public void aFunctionCatchingAFailureLeavesTheStatementCallingItWhole(final boolean parallelWrites,
                                                                         final boolean deferredApply) {
        start(parallelWrites, deferredApply);
        run("CREATE FUNCTION safe(x INT) RETURNS INT LANGUAGE SQL AS $$ BEGIN RETURN 10 / x;"
            + " EXCEPTION WHEN OTHER THEN RETURN -1; END $$");
        run("INSERT INTO t SELECT safe(v - 2) FROM num");
        assertEquals("-10,-1,10", rows("t", other));
        run("ALTER SESSION SET AUTOCOMMIT = FALSE");
        run("INSERT INTO t VALUES (safe(0))");
        run("INSERT INTO t VALUES (safe(5))");
        run("COMMIT");
        assertEquals("-10,-1,-1,2,10", rows("t", other));
    }
}
