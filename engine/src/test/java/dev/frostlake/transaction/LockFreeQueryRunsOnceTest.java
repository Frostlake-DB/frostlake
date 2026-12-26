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

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.executor.StatementCancellation;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DirectConnection;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A query that reads without holding the engine's data ({@code concurrency.parallelWrites}) is one statement however
 * the tables it read move: a table written once the query has its rows leaves it the answer of the moment it ended,
 * one row of QUERY_HISTORY and one query ID, with its functions called once for each row; a table written while it
 * reads has it read again inside the same statement, under the same query ID and the same cancel. Over HTTP sessions
 * and in-process connections, with the switch on and off. The other session acts from inside the engine's own
 * {@code execute}, after the statement has ended, or from inside a function the query calls.
 */
public class LockFreeQueryRunsOnceTest {

    private static final AtomicInteger CALLS = new AtomicInteger();

    /** What the query's function does at a call, by the call's number counted from 0. */
    private static final Map<Integer, Runnable> AT_CALL = new ConcurrentHashMap<Integer, Runnable>();

    /** The statement after whose end, and before whose answer, something else happens; and what. */
    private static final AtomicReference<String> MARKED = new AtomicReference<String>();
    private static volatile Runnable afterMarked;

    private DatabaseEngine engine;
    private boolean http;
    private boolean parallel;

    private ConcurrentDatabaseEngine wrapper;
    private SessionContext session;
    private SessionContext otherSession;

    private DirectConnection connection;
    private DirectConnection otherConnection;
    private volatile Statement running;

    private final AtomicReference<Throwable> otherFailure = new AtomicReference<Throwable>();

    /** What the query's function does: whatever the test set for this call, then its argument back. */
    public static int poke(final int value) {
        final Runnable act = AT_CALL.get(Integer.valueOf(CALLS.getAndIncrement()));
        if (act != null) {
            act.run();
        }
        return value;
    }

    private void open(final boolean overHttp, final boolean parallelWrites) throws SQLException {
        http = overHttp;
        parallel = parallelWrites;
        CALLS.set(0);
        AT_CALL.clear();
        MARKED.set(null);
        afterMarked = null;
        otherFailure.set(null);
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(new EngineConfig(properties)) {
            @Override
            public ExecutionResult execute(final String sql) {
                final ExecutionResult result = super.execute(sql);
                if (MARKED.compareAndSet(sql, null)) {
                    afterMarked.run();
                }
                return result;
            }
        };
        if (http) {
            wrapper = ConcurrentDatabaseEngine.sharing(engine);
            session = wrapper.createSession();
            otherSession = wrapper.createSession();
        } else {
            connection = new DirectConnection(engine);
            otherConnection = new DirectConnection(engine);
        }
        run("CREATE DATABASE d");
        run("USE d.PUBLIC");
        run("CREATE TABLE t (k INT)");
        run("INSERT INTO t VALUES (1), (2)");
        run("CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ class P { "
            + "public static int f(int x) { return dev.frostlake.transaction.LockFreeQueryRunsOnceTest.poke(x); } } $$");
    }

    private void close() throws SQLException {
        if (connection != null) {
            connection.close();
            otherConnection.close();
            connection = null;
            otherConnection = null;
        }
        if (wrapper != null) {
            wrapper.shutdown();
            wrapper = null;
        }
        if (engine != null) {
            engine.shutdown();
            engine = null;
        }
    }

    @AfterEach
    public void tearDown() throws SQLException {
        close();
    }

    private String mode() {
        return (http ? "over HTTP" : "in process") + (parallel ? ", computing beside" : ", one writer at a time");
    }

    /** Runs a statement of the session and answers its first row, the cells joined by a bar, or its refusal. */
    private String run(final String sql) throws SQLException {
        if (http) {
            final StatementCancellation token = new StatementCancellation(0);
            session.requestCame(token);
            StatementCancellation.offer(token);
            final ExecutionResult result;
            try {
                result = wrapper.execute(sql, session);
            } catch (final RuntimeException refused) {
                return "REFUSED " + refused.getMessage();
            } finally {
                StatementCancellation.offer(null);
                session.requestEnded(token);
            }
            if (!result.isSuccess()) {
                return "REFUSED " + result.getErrorMessage();
            }
            if (result.getResultSets().isEmpty() || result.getResultSets().get(0).getRows().isEmpty()) {
                return "";
            }
            final StringBuilder cells = new StringBuilder();
            for (final Object cell : result.getResultSets().get(0).getRows().get(0).getValues()) {
                cells.append(cells.length() == 0 ? "" : "|").append(cell);
            }
            return cells.toString();
        }
        try (Statement statement = connection.createStatement()) {
            running = statement;
            if (!statement.execute(sql)) {
                return "";
            }
            final ResultSet rows = statement.getResultSet();
            if (!rows.next()) {
                return "";
            }
            final StringBuilder cells = new StringBuilder();
            for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                cells.append(i == 1 ? "" : "|").append(rows.getString(i));
            }
            return cells.toString();
        } catch (final SQLException refused) {
            return "REFUSED " + refused.getMessage();
        } finally {
            running = null;
        }
    }

    /** Another session's statement, run to its end on a thread of its own while the calling thread waits. */
    private Runnable otherRuns(final String sql) {
        return new Runnable() {
            @Override
            public void run() {
                final Thread acting = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (http) {
                                final ExecutionResult result = wrapper.execute(sql, otherSession);
                                if (!result.isSuccess()) {
                                    otherFailure.set(new IllegalStateException(result.getErrorMessage()));
                                }
                            } else {
                                try (Statement statement = otherConnection.createStatement()) {
                                    statement.execute(sql);
                                }
                            }
                        } catch (final SQLException | RuntimeException failed) {
                            otherFailure.set(failed);
                        }
                    }
                });
                acting.start();
                try {
                    BoundedWait.join(acting);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    /** Has another session write the table once the statement has ended, before its answer is handed out. */
    private void writeAfter(final String sql) {
        if (!parallel) {
            // No statement of another session applies while a query holds the engine.
            return;
        }
        afterMarked = otherRuns("INSERT INTO d.PUBLIC.t VALUES (9)");
        MARKED.set(sql);
    }

    private void requireWritten() throws SQLException {
        assertNull(otherFailure.get(), mode() + ": " + otherFailure.get());
        assertNull(MARKED.get(), mode() + ": the other session wrote after the statement");
        assertEquals(parallel ? "12" : "3", run("SELECT SUM(k) FROM t"), mode());
    }

    private void aTableWrittenAfterTheAnswer(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        run("SELECT 'before'");
        final String before = run("SELECT LAST_QUERY_ID()");
        final String query = "SELECT SUM(poke(k)) FROM t";
        writeAfter(query);

        assertEquals("3", run(query), mode() + ": the rows of the moment the query ended");

        final String ids = run("SELECT LAST_QUERY_ID(-1), LAST_QUERY_ID(-3)");
        assertEquals(2, CALLS.get(), mode() + ": the function ran once for each row");
        assertEquals("1", run("SELECT COUNT(*) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY()) WHERE QUERY_TEXT = '"
            + query + "'"), mode() + ": one statement is listed");
        final String listed = run("SELECT QUERY_ID FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY()) WHERE QUERY_TEXT = '"
            + query + "'");
        assertEquals(listed + "|" + before, ids, mode() + ": the session's query IDs are one for each statement");
        requireWritten();
        close();
    }

    @Test
    public void aTableWrittenOnceTheQueryHasItsRowsLeavesOneStatement() throws SQLException {
        aTableWrittenAfterTheAnswer(true, true);
        aTableWrittenAfterTheAnswer(false, true);
        aTableWrittenAfterTheAnswer(true, false);
        aTableWrittenAfterTheAnswer(false, false);
    }

    private void aScanOfTheStatementBefore(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        run("SELECT 7 AS seven");
        final String query = "SELECT r.seven + (SELECT COUNT(*) FROM t) AS nine "
            + "FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) r";
        writeAfter(query);

        assertEquals("9", run(query), mode() + ": the scan read the statement before it");

        if (MARKED.get() != null) {
            // The statement was not one whose answer another session's write could follow: nothing was written.
            MARKED.set(null);
        } else {
            requireWritten();
        }
        close();
    }

    @Test
    public void aScanOfTheLastResultReadsTheStatementBeforeIt() throws SQLException {
        aScanOfTheStatementBefore(true, true);
        aScanOfTheStatementBefore(false, true);
        aScanOfTheStatementBefore(true, false);
        aScanOfTheStatementBefore(false, false);
    }

    private void aTableWrittenWhileTheQueryReads(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        final String query = "SELECT SUM(poke(k)) FROM t";
        if (parallel) {
            AT_CALL.put(Integer.valueOf(0), otherRuns("INSERT INTO d.PUBLIC.t VALUES (9)"));
        }

        assertEquals(parallel ? "12" : "3", run(query), mode() + ": the rows the second reading found");

        assertEquals(parallel ? 5 : 2, CALLS.get(), mode() + ": two rows read, then three read again");
        assertNull(otherFailure.get(), mode() + ": " + otherFailure.get());
        final String last = run("SELECT LAST_QUERY_ID()");
        assertEquals("1|" + last, run("SELECT COUNT(*), MAX(QUERY_ID) FROM TABLE(INFORMATION_SCHEMA.QUERY_HISTORY()) "
            + "WHERE QUERY_TEXT = '" + query + "'"), mode() + ": both readings are one statement");
        close();
    }

    @Test
    public void aTableWrittenWhileTheQueryReadsIsReadAgainInsideTheStatement() throws SQLException {
        aTableWrittenWhileTheQueryReads(true, true);
        aTableWrittenWhileTheQueryReads(false, true);
        aTableWrittenWhileTheQueryReads(true, false);
        aTableWrittenWhileTheQueryReads(false, false);
    }

    private void aScanReadAgain(final boolean overHttp, final boolean parallelWrites) throws SQLException {
        open(overHttp, parallelWrites);
        run("SELECT 7 AS seven");
        if (parallel) {
            AT_CALL.put(Integer.valueOf(0), otherRuns("INSERT INTO d.PUBLIC.t VALUES (9)"));
        }

        assertEquals(parallel ? "33" : "17", run("SELECT SUM(r.seven + poke(t.k)) "
            + "FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) r, t"), mode() + ": both readings scanned the statement before");

        assertEquals(parallel ? 5 : 2, CALLS.get(), mode());
        assertNull(otherFailure.get(), mode() + ": " + otherFailure.get());
        close();
    }

    @Test
    public void aScanOfTheLastResultReadAgainStillReadsTheStatementBeforeIt() throws SQLException {
        aScanReadAgain(true, true);
        aScanReadAgain(false, true);
        aScanReadAgain(true, false);
        aScanReadAgain(false, false);
    }

    private void aCancelDuringTheSecondReading(final boolean overHttp) throws SQLException {
        open(overHttp, true);
        AT_CALL.put(Integer.valueOf(0), otherRuns("INSERT INTO d.PUBLIC.t VALUES (9)"));
        // The second reading's first call: the client cancels what it sent.
        AT_CALL.put(Integer.valueOf(2), new Runnable() {
            @Override
            public void run() {
                try {
                    if (http) {
                        session.cancelRunning();
                    } else {
                        running.cancel();
                    }
                } catch (final SQLException failed) {
                    otherFailure.set(failed);
                }
            }
        });

        assertEquals("REFUSED SQL execution canceled", run("SELECT SUM(poke(k)) FROM t"),
            mode() + ": the cancel reached the second reading");

        assertNull(otherFailure.get(), mode() + ": " + otherFailure.get());
        assertEquals("12", run("SELECT SUM(k) FROM t"), mode());
        close();
    }

    @Test
    public void aCancelReachesTheStatementWhileItReadsAgain() throws SQLException {
        aCancelDuringTheSecondReading(true);
        aCancelDuringTheSecondReading(false);
    }
}
