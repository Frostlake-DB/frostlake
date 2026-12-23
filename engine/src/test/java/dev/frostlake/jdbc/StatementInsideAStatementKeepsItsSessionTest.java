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

package dev.frostlake.jdbc;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A statement sent from inside a statement the same thread runs - a handler that reaches the engine through an
 * in-process connection or a session of the sessions' engine - runs in its own session and leaves the thread to
 * the statement around it as it found it: the outer statement goes on in its own session and its open
 * transaction, and its connection or session keeps its place and its transaction once the statement is over.
 * Whichever of the two request paths the outer and the inner statement take.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class StatementInsideAStatementKeepsItsSessionTest {

    private static final String INNER_QUERY =
        "SELECT CURRENT_SCHEMA(), (SELECT COUNT(*) FROM d.own.t), CURRENT_TRANSACTION() IS NULL";

    private static volatile Callable<String> inner;
    private static volatile String innerAnswer;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine sessions;

    /** What the outer statement calls: a statement of another session, sent on the outer statement's own thread. */
    public static int askInside(final int value) throws Exception {
        // A connection writes a boolean in capitals, a session's row holds the value.
        innerAnswer = inner.call().toLowerCase(Locale.ROOT);
        return value;
    }

    @AfterEach
    public void tearDown() {
        if (sessions != null) {
            sessions.shutdown();
        }
        if (engine != null) {
            engine.shutdown();
        }
    }

    private void start(final boolean parallelWrites) {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(config);
        sessions = ConcurrentDatabaseEngine.sharing(engine);
        final SessionContext setup = sessions.createSession();
        say(setup, "CREATE DATABASE d");
        say(setup, "CREATE SCHEMA d.own");
        say(setup, "CREATE TABLE d.own.t (k INT)");
        assertEquals("Function ASK_INSIDE successfully created.", say(setup, """
            CREATE FUNCTION d.PUBLIC.ask_inside(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) throws Exception {
                return dev.frostlake.jdbc.StatementInsideAStatementKeepsItsSessionTest.askInside(x); } } $$"""));
        innerAnswer = null;
    }

    /** A statement's answer through a session of the sessions' engine. */
    private String say(final SessionContext in, final String sql) {
        try {
            final StringBuilder out = new StringBuilder();
            for (final Row row : sessions.executeQuery(sql, in).getRows()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < row.getValues().size(); i++) {
                    out.append(i == 0 ? "" : "|").append(row.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** A statement's answer through a connection. */
    private static String say(final Connection connection, final String sql) {
        try (Statement statement = connection.createStatement()) {
            if (!statement.execute(sql)) {
                return "count " + statement.getUpdateCount();
            }
            final ResultSet rows = statement.getResultSet();
            final ResultSetMetaData columns = rows.getMetaData();
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 1; i <= columns.getColumnCount(); i++) {
                    out.append(i == 1 ? "" : "|").append(rows.getString(i));
                }
            }
            return out.toString();
        } catch (final SQLException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    private static void perform(final String answered) {
        assertFalse(answered.startsWith("REFUSED"), answered);
    }

    private static Callable<String> through(final Connection connection) {
        return new Callable<String>() {
            @Override
            public String call() {
                return say(connection, INNER_QUERY);
            }
        };
    }

    private Callable<String> through(final SessionContext session) {
        return new Callable<String>() {
            @Override
            public String call() {
                return say(session, INNER_QUERY);
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aConnectionsStatementKeepsItsSessionPastAStatementOfAnotherConnection(final boolean parallelWrites)
            throws SQLException {
        start(parallelWrites);
        try (DirectConnection outer = new DirectConnection(engine);
             DirectConnection other = new DirectConnection(engine)) {
            perform(say(other, "USE SCHEMA d.PUBLIC"));
            inner = through(other);
            outerKeepsItsSession(outer);
            assertEquals("PUBLIC|0", say(other, "SELECT CURRENT_SCHEMA(), COUNT(*) FROM d.own.t"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aConnectionsStatementKeepsItsSessionPastARequestOfASession(final boolean parallelWrites)
            throws SQLException {
        start(parallelWrites);
        final SessionContext other = sessions.createSession();
        try (DirectConnection outer = new DirectConnection(engine)) {
            perform(say(other, "USE SCHEMA d.PUBLIC"));
            inner = through(other);
            outerKeepsItsSession(outer);
            assertEquals("PUBLIC|0", say(other, "SELECT CURRENT_SCHEMA(), COUNT(*) FROM d.own.t"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionsRequestKeepsItsSessionPastAStatementOfAConnection(final boolean parallelWrites)
            throws SQLException {
        start(parallelWrites);
        final SessionContext outer = sessions.createSession();
        try (DirectConnection other = new DirectConnection(engine)) {
            perform(say(other, "USE SCHEMA d.PUBLIC"));
            inner = through(other);
            perform(say(outer, "USE SCHEMA d.own"));
            perform(say(outer, "BEGIN"));
            assertEquals("1", say(outer, "INSERT INTO t VALUES (1)"));
            final Long transaction = outer.getTransactionId();

            assertEquals("7", say(outer, "SELECT d.PUBLIC.ask_inside(7)"));
            assertEquals("public|0|true", innerAnswer);
            assertEquals("1", say(outer, "INSERT INTO t SELECT d.PUBLIC.ask_inside(2)"));
            assertEquals("public|0|true", innerAnswer);

            assertEquals(transaction, outer.getTransactionId(), "the outer session's transaction is still its own");
            assertEquals("OWN|1 ;; OWN|2", say(outer, "SELECT CURRENT_SCHEMA(), k FROM t ORDER BY k"));
            assertEquals("PUBLIC|0", say(other, "SELECT CURRENT_SCHEMA(), COUNT(*) FROM d.own.t"));
            perform(say(outer, "ROLLBACK"));
            assertEquals("0", say(other, "SELECT COUNT(*) FROM d.own.t"));
        }
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "no transaction is left open");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStatementOfTheSameConnectionRunsInItsSessionAndLeavesItToTheOuterOne(final boolean parallelWrites)
            throws SQLException {
        start(parallelWrites);
        try (DirectConnection connection = new DirectConnection(engine)) {
            inner = through(connection);
            perform(say(connection, "USE SCHEMA d.own"));
            perform(say(connection, "BEGIN"));
            assertEquals("count 1", say(connection, "INSERT INTO t VALUES (1)"));
            final String transaction = say(connection, "SELECT CURRENT_TRANSACTION()");

            assertEquals("7", say(connection, "SELECT d.PUBLIC.ask_inside(7)"));
            assertEquals("own|1|false", innerAnswer, "the same session: its schema, its transaction and its row");
            assertEquals("count 1", say(connection, "INSERT INTO t SELECT d.PUBLIC.ask_inside(2)"));

            assertEquals(transaction, say(connection, "SELECT CURRENT_TRANSACTION()"));
            assertEquals("OWN|1 ;; OWN|2", say(connection, "SELECT CURRENT_SCHEMA(), k FROM t ORDER BY k"));
            perform(say(connection, "ROLLBACK"));
            assertEquals("0", say(connection, "SELECT COUNT(*) FROM t"));
        }
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "no transaction is left open");
    }

    /** The outer connection, in a transaction of its own, runs a query and an INSERT that each send a statement. */
    private void outerKeepsItsSession(final DirectConnection outer) {
        perform(say(outer, "USE SCHEMA d.own"));
        perform(say(outer, "BEGIN"));
        assertEquals("count 1", say(outer, "INSERT INTO t VALUES (1)"));
        final String transaction = say(outer, "SELECT CURRENT_TRANSACTION()");
        assertFalse("null".equals(transaction), transaction);

        assertEquals("7", say(outer, "SELECT d.PUBLIC.ask_inside(7)"));
        assertEquals("public|0|true", innerAnswer,
            "the inner statement ran in its own session, outside the outer one's transaction");
        assertEquals("count 1", say(outer, "INSERT INTO t SELECT d.PUBLIC.ask_inside(2)"));
        assertEquals("public|0|true", innerAnswer);

        assertEquals(transaction, say(outer, "SELECT CURRENT_TRANSACTION()"),
            "the outer connection's transaction is still its own");
        assertEquals("OWN|1 ;; OWN|2", say(outer, "SELECT CURRENT_SCHEMA(), k FROM t ORDER BY k"));
        perform(say(outer, "ROLLBACK"));
        assertEquals("0", say(outer, "SELECT COUNT(*) FROM t"));
        assertTrue(engine.getTransactionManager().getActiveTransactions().isEmpty(), "no transaction is left open");
    }
}
