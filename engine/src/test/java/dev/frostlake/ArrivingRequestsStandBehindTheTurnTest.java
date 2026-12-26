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
package dev.frostlake;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DirectConnection;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The requests that arrive while a statement holds the turn - it was passed over for a database and the data by the
 * requests before them - stand behind it whichever way they reach the engine: a session's query and a session's
 * statement that writes, and a query of an in-process connection. They run once the turn is given up.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class ArrivingRequestsStandBehindTheTurnTest {

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine sessions;
    private DirectConnection connection;

    @AfterEach
    public void tearDown() throws SQLException {
        if (connection != null) {
            connection.close();
        }
        if (sessions != null) {
            sessions.shutdown();
        }
        if (engine != null) {
            engine.shutdown();
        }
    }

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aSessionsRequestAndAConnectionsRequestStandBehindAndRunAfterIt(final boolean parallelWrites)
            throws Exception {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(config);
        sessions = ConcurrentDatabaseEngine.sharing(engine);
        final SessionContext reading = sessions.createSession();
        final SessionContext writing = sessions.createSession();
        assertEquals("Database D successfully created.", say(reading, "CREATE DATABASE d"));
        assertEquals("Table T successfully created.", say(reading, "CREATE TABLE d.PUBLIC.t (k INT)"));
        assertEquals("Table U successfully created.", say(reading, "CREATE TABLE d.PUBLIC.u (k INT)"));
        assertEquals("1", say(reading, "INSERT INTO d.PUBLIC.t VALUES (7)"));
        connection = new DirectConnection(engine);
        final EngineAccess access = engine.access();
        final EngineWaitingTurn turn = access.dataLock().turn();

        final String[] answers = new String[3];
        final Thread query = new Thread(new Runnable() {
            @Override
            public void run() {
                answers[0] = say(reading, "SELECT k FROM d.PUBLIC.t");
            }
        }, "a session's query");
        final Thread insert = new Thread(new Runnable() {
            @Override
            public void run() {
                answers[1] = say(writing, "INSERT INTO d.PUBLIC.u VALUES (8)");
            }
        }, "a session's statement that writes");
        final Thread connected = new Thread(new Runnable() {
            @Override
            public void run() {
                try (final Statement statement = connection.createStatement();
                     final ResultSet rows = statement.executeQuery("SELECT k + 1 FROM d.PUBLIC.t")) {
                    answers[2] = rows.next() ? rows.getString(1) : "no row";
                } catch (final SQLException | RuntimeException refused) {
                    answers[2] = "REFUSED " + refused.getMessage();
                }
            }
        }, "a connection's query");
        // A statement that was passed over shares the engine and has the turn.
        access.engineLock().readLock().lock();
        try {
            final EnginePassedOver statement = turn.begin();
            try {
                for (int i = 0; i < EngineWaitingTurn.PATIENCE; i++) {
                    turn.passedOver(statement);
                }
                for (final Thread arriving : new Thread[] {query, insert, connected}) {
                    arriving.setDaemon(true);
                    arriving.start();
                    BlockedThread.await(arriving, EngineWaitingTurn.class, "standBehind", null);
                }
                assertNull(answers[0], "the session's query ran past the turn");
                assertNull(answers[1], "the session's statement ran past the turn");
                assertNull(answers[2], "the connection's query ran past the turn");
            } finally {
                turn.done(statement);
            }
        } finally {
            access.engineLock().readLock().unlock();
        }
        BoundedWait.join(query);
        BoundedWait.join(insert);
        BoundedWait.join(connected);
        assertEquals("7", answers[0]);
        assertEquals("1", answers[1]);
        assertEquals("8", answers[2]);
        assertEquals("8", say(reading, "SELECT k FROM d.PUBLIC.u"));
    }
}
