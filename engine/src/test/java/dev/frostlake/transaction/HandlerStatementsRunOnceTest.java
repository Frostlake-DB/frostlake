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

import dev.frostlake.BlockedThread;
import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.EngineAccess;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DirectConnection;

import com.snowflake.snowpark_java.Session;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A statement that reaches a handler which may act outside the engine - a function written in Java, JavaScript,
 * Python or Scala and not declared IMMUTABLE, a procedure written in one of them - is computed once, whatever other
 * sessions write meanwhile ({@code concurrency.parallelWrites}): it holds the data while it runs, so the handler is
 * called once for each row. A statement whose handlers are all declared IMMUTABLE reads and computes beside other
 * sessions' statements as one that calls none does, and is computed again where a table it read was written. Over
 * HTTP sessions and in-process connections, with the switch on and off.
 *
 * <p>The other session writes from inside the statement: the handler's first call starts its INSERT and goes on once
 * that has ended or has come to wait for what the statement holds.
 */
public class HandlerStatementsRunOnceTest {

    private static final AtomicInteger CALLS = new AtomicInteger();

    /** What the handler's first call does. */
    private static volatile Runnable atFirstCall;

    private DatabaseEngine engine;
    private boolean http;
    private boolean parallel;

    private ConcurrentDatabaseEngine wrapper;
    private SessionContext session;
    private SessionContext otherSession;

    private DirectConnection connection;
    private DirectConnection otherConnection;

    /** The other session's thread, and whether its statement had ended by the time the handler went on. */
    private volatile Thread writer;
    private volatile boolean wroteMeanwhile;

    private final AtomicReference<Throwable> otherFailure = new AtomicReference<Throwable>();

    /** What the statements' function does: at its first call whatever the test set, then its argument back. */
    public static int poke(final int value) {
        final Runnable act = atFirstCall;
        if (CALLS.getAndIncrement() == 0 && act != null) {
            act.run();
        }
        return value;
    }

    private void open(final boolean overHttp, final boolean parallelWrites) throws SQLException {
        open(overHttp, parallelWrites, new Properties());
    }

    /** {@link #open(boolean, boolean)} on an engine with more than the switch set. */
    private void open(final boolean overHttp, final boolean parallelWrites, final Properties properties)
            throws SQLException {
        http = overHttp;
        parallel = parallelWrites;
        CALLS.set(0);
        atFirstCall = null;
        writer = null;
        wroteMeanwhile = false;
        otherFailure.set(null);
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        start(properties);
        run("CREATE DATABASE d");
        run("USE d.PUBLIC");
        run("CREATE TABLE t (k INT)");
        run("INSERT INTO t VALUES (1), (2)");
        run("CREATE TABLE u (k INT)");
        run("INSERT INTO u VALUES (1), (2)");
        assertEquals("", refusalOf(run("""
            CREATE FUNCTION poke(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'P.f' AS $$ class P {
            public static int f(int x) { return dev.frostlake.transaction.HandlerStatementsRunOnceTest.poke(x); } } $$
            """)), mode());
        assertEquals("", refusalOf(run("""
            CREATE FUNCTION pure(x INT) RETURNS INT LANGUAGE JAVA IMMUTABLE HANDLER = 'P.f' AS $$ class P {
            public static int f(int x) { return dev.frostlake.transaction.HandlerStatementsRunOnceTest.poke(x); } } $$
            """)), mode());
    }

    /** Starts an engine, and the two sessions or connections on it. */
    private void start(final Properties properties) throws SQLException {
        engine = new DatabaseEngine(new EngineConfig(properties));
        if (http) {
            wrapper = ConcurrentDatabaseEngine.sharing(engine);
            session = wrapper.createSession();
            otherSession = wrapper.createSession();
        } else {
            connection = new DirectConnection(engine);
            otherConnection = new DirectConnection(engine);
        }
    }

    private void close() throws SQLException {
        atFirstCall = null;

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
            final ExecutionResult result;
            try {
                result = wrapper.execute(sql, session);
            } catch (final RuntimeException refused) {
                return "REFUSED " + refused.getMessage();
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
        }
    }

    /**
     * Has the other session write a table from inside the statement that calls the function next: its INSERT is
     * started, and the statement goes on once the INSERT has ended or waits for what the statement holds.
     */
    private void anotherSessionWrites(final String table) {
        anotherSessionRuns("INSERT INTO d.PUBLIC." + table + " VALUES (9)");
    }

    /** {@link #anotherSessionWrites} for whatever statement the other session is to run. */
    private void anotherSessionRuns(final String sql) {
        atFirstCall = new Runnable() {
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
                }, "other-session-writer");
                writer = acting;
                acting.start();
                final long patience = System.nanoTime() + TimeUnit.SECONDS.toNanos(300);
                while (acting.isAlive() && !BlockedThread.standsStillIn(acting, EngineAccess.class, "run")) {
                    if (System.nanoTime() > patience) {
                        fail(mode() + ": the other session's statement neither ended nor came to wait");
                    }
                    Thread.onSpinWait();
                }
                wroteMeanwhile = !acting.isAlive();
            }
        };
    }

    /** The other session's INSERT, held up by the statement or not, has ended: its row is in the table. */
    private void requireWritten(final String table, final String expected) throws SQLException {
        final Thread acting = writer;
        if (acting == null) {
            fail(mode() + ": the statement did not call its function");
        }
        try {
            BoundedWait.join(acting);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        assertNull(otherFailure.get(), mode() + ": " + otherFailure.get());
        assertEquals(expected, run("SELECT COUNT(*), SUM(k) FROM " + table), mode() + ": what " + table + " holds");
    }

    /**
     * A statement that reaches the handler is computed once: the other session's INSERT waits for it, the handler
     * is called once for each of the two rows, and the statement answers for the rows that stood when it began.
     */
    private void once(final boolean overHttp, final boolean parallelWrites, final String[] setup,
                      final String statement, final String answer, final String written,
                      final String writtenHolds, final String probe, final String probed) throws SQLException {
        open(overHttp, parallelWrites);
        for (final String made : setup) {
            assertEquals("", refusalOf(run(made)), mode() + ": " + made);
        }
        anotherSessionWrites(written);

        final String answered = run(statement);

        if (answer != null) {
            assertEquals(answer, answered, mode() + ": " + statement);
        } else {
            assertEquals("", refusalOf(answered), mode() + ": " + statement);
        }
        assertEquals(2, CALLS.get(), mode() + ": the handler ran once for each row of " + statement);
        assertFalse(wroteMeanwhile, mode() + ": the other session's INSERT waited for " + statement);
        requireWritten(written, writtenHolds);
        if (probe != null) {
            assertEquals(probed, run(probe), mode() + ": " + probe);
        }
        close();
    }

    private static String refusalOf(final String answered) {
        return answered.startsWith("REFUSED") ? answered : "";
    }

    private void onceEveryWay(final String[] setup, final String statement, final String answer,
                              final String written, final String writtenHolds, final String probe,
                              final String probed) throws SQLException {
        once(true, true, setup, statement, answer, written, writtenHolds, probe, probed);
        once(false, true, setup, statement, answer, written, writtenHolds, probe, probed);
        once(true, false, setup, statement, answer, written, writtenHolds, probe, probed);
        once(false, false, setup, statement, answer, written, writtenHolds, probe, probed);
    }

    @Test
    public void aQueryCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "SELECT SUM(poke(k)) FROM t", "3", "t", "3|12", null, null);
    }

    @Test
    public void aQueryThroughAViewCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {"CREATE VIEW v AS SELECT poke(k) AS p FROM t"},
            "SELECT SUM(p) FROM v", "3", "t", "3|12", null, null);
    }

    @Test
    public void aQueryThroughASqlFunctionCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {"CREATE FUNCTION wrap(x INT) RETURNS INT AS 'poke(x) + 100'"},
            "SELECT SUM(wrap(k)) FROM t", "203", "t", "3|12", null, null);
    }

    @Test
    public void aQueryOverAMaskedColumnCallsThePolicysHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {
            "CREATE MASKING POLICY mp AS (v INT) RETURNS INT -> poke(v) + 100",
            "ALTER TABLE t MODIFY COLUMN k SET MASKING POLICY mp"},
            "SELECT SUM(k) FROM t", "203", "t", "3|312", null, null);
    }

    @Test
    public void aQueryOverGuardedRowsCallsThePolicysHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {
            "CREATE ROW ACCESS POLICY rp AS (v INT) RETURNS BOOLEAN -> poke(v) > 0",
            "ALTER TABLE t ADD ROW ACCESS POLICY rp ON (k)"},
            "SELECT SUM(k) FROM t", "3", "t", "3|12", null, null);
    }

    @Test
    public void aQueryOfAnOpenTransactionCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {"BEGIN TRANSACTION", "INSERT INTO u VALUES (5)"},
            "SELECT SUM(poke(k)) FROM t", "3", "t", "3|12", null, null);
    }

    @Test
    public void anInsertFromAQueryCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "INSERT INTO u SELECT poke(k) + 10 FROM t", null, "t", "3|12",
            "SELECT COUNT(*), SUM(k) FROM u", "4|26");
    }

    @Test
    public void anInsertOfAnOpenTransactionCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {"BEGIN TRANSACTION", "INSERT INTO u VALUES (5)"},
            "INSERT INTO u SELECT poke(k) + 10 FROM t", null, "t", "3|12",
            "SELECT COUNT(*), SUM(k) FROM u", "5|31");
    }

    @Test
    public void aTableMadeFromAQueryCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "CREATE TABLE c AS SELECT poke(k) AS p FROM t", null, "t", "3|12",
            "SELECT COUNT(*), SUM(p) FROM c", "2|3");
    }

    @Test
    public void anUpdateCallsTheHandlerOfItsSetOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "UPDATE u SET k = poke(k) + 10", null, "u", "3|32", null, null);
    }

    @Test
    public void anUpdateCallsTheHandlerOfItsWhereOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "UPDATE u SET k = k + 10 WHERE poke(k) > 0", null, "u", "3|32", null, null);
    }

    @Test
    public void aDeleteCallsTheHandlerOfItsWhereOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "DELETE FROM u WHERE poke(k) > 0", null, "u", "1|9", null, null);
    }

    @Test
    public void aMergeCallsTheHandlerOfItsSourceOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], """
            MERGE INTO u USING (SELECT poke(k) AS k FROM t) s ON u.k = s.k
            WHEN MATCHED THEN UPDATE SET k = s.k + 10
            WHEN NOT MATCHED THEN INSERT (k) VALUES (s.k)
            """, null, "t", "3|12", "SELECT COUNT(*), SUM(k) FROM u", "2|23");
    }

    @Test
    public void aMergeCallsTheHandlerOfItsSetOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], """
            MERGE INTO u USING t ON u.k = t.k
            WHEN MATCHED THEN UPDATE SET k = poke(t.k) + 10
            """, null, "u", "3|32", null, null);
    }

    /** A default whose function was replaced by one that reaches a handler is refused, the handler not called. */
    private void notCalledByADefault(final boolean overHttp, final boolean parallelWrites) throws SQLException {
        open(overHttp, parallelWrites);
        for (final String made : new String[] {
            "CREATE FUNCTION wrap(x INT) RETURNS INT AS 'x + 100'",
            "CREATE TABLE dflt (k INT, p INT DEFAULT wrap(7))",
            "CREATE OR REPLACE FUNCTION wrap(x INT) RETURNS INT AS 'poke(x) + 100'"}) {
            assertEquals("", refusalOf(run(made)), mode() + ": " + made);
        }
        assertEquals("REFUSED SQL compilation error:\nInvalid column default expression [(POKE(X)) + 100]",
            run("INSERT INTO dflt (k) SELECT k FROM t"), mode());
        assertEquals(0, CALLS.get(), mode() + ": the handler was called");
        assertEquals("0", run("SELECT COUNT(*) FROM dflt"), mode());
        close();
    }

    @Test
    public void aRowStoredWithADefaultCallsNoHandler() throws SQLException {
        notCalledByADefault(true, true);
        notCalledByADefault(false, true);
        notCalledByADefault(true, false);
        notCalledByADefault(false, false);
    }

    @Test
    public void aSqlProceduresStatementCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {"""
            CREATE PROCEDURE copy_all() RETURNS VARCHAR LANGUAGE SQL AS $$
            BEGIN
                INSERT INTO u SELECT poke(k) + 10 FROM t;
                RETURN 'copied';
            END
            $$
            """}, "CALL copy_all()", "copied", "t", "3|12", "SELECT COUNT(*), SUM(k) FROM u", "4|26");
    }

    @Test
    public void aSqlProceduresExpressionCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[] {"""
            CREATE PROCEDURE summed() RETURNS INT LANGUAGE SQL AS $$
            BEGIN
                LET s INT := (SELECT SUM(poke(k)) FROM t);
                RETURN s;
            END
            $$
            """}, "CALL summed()", "3", "t", "3|12", null, null);
    }

    @Test
    public void aBlocksStatementsCallTheirHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], """
            BEGIN
                CREATE TABLE c AS SELECT poke(k) AS p FROM t;
                RETURN 'made';
            END
            """, "made", "t", "3|12", "SELECT COUNT(*), SUM(p) FROM c", "2|3");
    }

    @Test
    public void aStatementRunFromItsTextCallsItsHandlerOnceForEachRow() throws SQLException {
        onceEveryWay(new String[0], "EXECUTE IMMEDIATE 'UPDATE u SET k = poke(k) + 10'", null, "u", "3|32",
            null, null);
    }

    /**
     * A DML statement of a block that holds the data while it runs - here one that calls a system function - holds
     * its database alone and shares the data, so that such statements of other databases run beside it, and runs
     * again holding all of the data where it meets something held. One that reaches a handler holds all of the data
     * from its start instead: the other database's statement waits for it, and it is computed once.
     */
    private void aStatementThatHoldsTheData(final boolean overHttp, final boolean parallelWrites)
            throws SQLException {
        open(overHttp, parallelWrites);
        final String[] setup = {
            "CREATE DATABASE b",
            "CREATE TABLE b.PUBLIC.bt (k INT)",
            "INSERT INTO b.PUBLIC.bt VALUES (1), (2)",
            "USE d.PUBLIC"};
        for (final String made : setup) {
            assertEquals("", refusalOf(run(made)), mode() + ": " + made);
        }
        if (http) {
            assertEquals(null, wrapper.execute("USE b.PUBLIC", otherSession).getErrorMessage(), mode());
        } else {
            try (Statement statement = otherConnection.createStatement()) {
                statement.execute("USE b.PUBLIC");
            }
        }
        anotherSessionRuns("""
            BEGIN
                INSERT INTO bt SELECT k + 10 FROM bt WHERE SYSTEM$TYPEOF(k) IS NOT NULL;
            END;
            """);

        final String answered = run("""
            BEGIN
                INSERT INTO u SELECT poke(k) + 10 FROM t WHERE SYSTEM$TYPEOF(k) IS NOT NULL;
            END;
            """);

        assertEquals("", refusalOf(answered), mode());
        assertEquals(2, CALLS.get(), mode() + ": the handler ran once for each row");
        assertFalse(wroteMeanwhile, mode() + ": the other database's statement waited for the data");
        final Thread acting = writer;
        try {
            BoundedWait.join(acting);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        assertNull(otherFailure.get(), mode() + ": " + otherFailure.get());
        assertEquals("4|26", run("SELECT COUNT(*), SUM(k) FROM u"), mode());
        assertEquals("4|26", run("SELECT COUNT(*), SUM(k) FROM b.PUBLIC.bt"), mode());
        close();
    }

    @Test
    public void aStatementThatHoldsTheDataHoldsAllOfItWhereItReachesAHandler() throws SQLException {
        aStatementThatHoldsTheData(true, true);
        aStatementThatHoldsTheData(false, true);
        aStatementThatHoldsTheData(true, false);
        aStatementThatHoldsTheData(false, false);
    }

    /**
     * On an engine that keeps a write-ahead log the statement is computed once as well, and a restart restores what
     * it stored without calling the handler again.
     */
    private void aLoggedStatement(final boolean overHttp, final boolean parallelWrites)
            throws SQLException, IOException {
        final Path dir = Files.createTempDirectory("handler_once_");
        try {
            Files.createDirectories(dir.resolve("stages"));
            final Properties logged = new Properties();
            logged.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
            logged.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal.log").toString());
            open(overHttp, parallelWrites, logged);
            anotherSessionWrites("t");

            assertEquals("", refusalOf(run("INSERT INTO u SELECT poke(k) + 10 FROM t")), mode());

            assertEquals(2, CALLS.get(), mode() + ": the handler ran once for each row");
            assertFalse(wroteMeanwhile, mode() + ": the other session's INSERT waited for the statement");
            requireWritten("t", "3|12");
            assertEquals("4|26", run("SELECT COUNT(*), SUM(k) FROM u"), mode());
            close();

            start(logged);
            assertEquals("", refusalOf(run("USE d.PUBLIC")), mode());
            assertEquals("4|26", run("SELECT COUNT(*), SUM(k) FROM u"), mode() + ": after the restart");
            assertEquals("3|12", run("SELECT COUNT(*), SUM(k) FROM t"), mode() + ": after the restart");
            assertEquals(2, CALLS.get(), mode() + ": the restart called no handler");
            close();
        } finally {
            close();
            delete(dir.toFile());
        }
    }

    private static void delete(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                delete(child);
            }
        }
        file.delete();
    }

    @Test
    public void aLoggedStatementCallsItsHandlerOnceAndARestartCallsNone() throws SQLException, IOException {
        aLoggedStatement(true, true);
        aLoggedStatement(false, true);
        aLoggedStatement(true, false);
        aLoggedStatement(false, false);
    }

    /** A Java procedure's handler: it acts as the function's first call does, then copies the rows. */
    public static String copied(final Session session) {
        poke(0);
        session.sql("INSERT INTO u SELECT k + 10 FROM t").collect();
        return "copied";
    }

    private void aJavaProcedure(final boolean overHttp, final boolean parallelWrites) throws SQLException {
        open(overHttp, parallelWrites);
        assertEquals("", refusalOf(run("""
            CREATE PROCEDURE copy_all() RETURNS VARCHAR LANGUAGE JAVA RUNTIME_VERSION = '11'
            PACKAGES = ('com.snowflake:snowpark:latest') HANDLER = 'H.run' EXECUTE AS CALLER AS $$
            import com.snowflake.snowpark_java.Session;
            class H {
                public String run(final Session s) {
                    return dev.frostlake.transaction.HandlerStatementsRunOnceTest.copied(s);
                }
            }
            $$
            """)), mode());
        anotherSessionWrites("t");

        assertEquals("copied", run("CALL copy_all()"), mode());

        assertEquals(1, CALLS.get(), mode() + ": the handler ran once");
        assertFalse(wroteMeanwhile, mode() + ": the other session's INSERT waited for the CALL");
        requireWritten("t", "3|12");
        assertEquals("4|26", run("SELECT COUNT(*), SUM(k) FROM u"), mode() + ": the rows that stood were copied");
        close();
    }

    @Test
    public void aJavaProceduresHandlerRunsOnce() throws SQLException {
        aJavaProcedure(true, true);
        aJavaProcedure(false, true);
        aJavaProcedure(true, false);
        aJavaProcedure(false, false);
    }

    /**
     * A handler declared IMMUTABLE is taken at its word: the statement reads without holding the data, the other
     * session's INSERT ends while it reads, and it is computed again over the rows that stand then.
     */
    private void besideWhereImmutable(final boolean overHttp, final boolean parallelWrites, final String statement,
                                      final String besideAnswer, final String heldAnswer, final String probe,
                                      final String besideProbed, final String heldProbed) throws SQLException {
        open(overHttp, parallelWrites);
        anotherSessionWrites("t");

        final String answered = run(statement);

        if (besideAnswer != null) {
            assertEquals(parallel ? besideAnswer : heldAnswer, answered, mode() + ": " + statement);
        } else {
            assertEquals("", refusalOf(answered), mode() + ": " + statement);
        }
        assertEquals(parallel ? 5 : 2, CALLS.get(), mode() + ": two rows read, and with the switch three read again");
        assertEquals(parallel, wroteMeanwhile, mode() + ": the other session's INSERT ended beside " + statement);
        requireWritten("t", "3|12");
        if (probe != null) {
            assertEquals(parallel ? besideProbed : heldProbed, run(probe), mode() + ": " + probe);
        }
        close();
    }

    @Test
    public void aStatementWhoseHandlersAreImmutableComputesBesideOtherSessions() throws SQLException {
        final boolean[] both = {true, false};
        for (final boolean overHttp : both) {
            for (final boolean parallelWrites : both) {
                besideWhereImmutable(overHttp, parallelWrites, "SELECT SUM(pure(k)) FROM t", "12", "3",
                    null, null, null);
                besideWhereImmutable(overHttp, parallelWrites, "INSERT INTO u SELECT pure(k) + 10 FROM t", null, null,
                    "SELECT COUNT(*), SUM(k) FROM u", "5|45", "4|26");
                besideWhereImmutable(overHttp, parallelWrites, "CREATE TABLE c AS SELECT pure(k) AS p FROM t", null,
                    null, "SELECT COUNT(*), SUM(p) FROM c", "3|12", "2|3");
            }
        }
    }
}
