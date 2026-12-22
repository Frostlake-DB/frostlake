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
import dev.frostlake.security.SessionDirectory;
import dev.frostlake.storage.Row;
import dev.frostlake.transaction.Transaction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * SYSTEM$ABORT_SESSION sent on a connection that shares the engine's own session, naming a session of a wrapper that
 * shares the engine, while a request of that session waits for the engine: the abort answers, the waiting request is
 * refused as the request of a session that no longer exists, and the session ends with its transaction rolled back.
 * The connection ends the aborted session once its statement holds nothing of the engine; ending it while it held
 * the engine waited for the request, which waited for the engine.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class SharedSessionAbortBesideRequestTest {

    private static final long JOIN_MILLIS = 120000L;

    private static volatile CountDownLatch reached;
    private static volatile CountDownLatch release;

    private DatabaseEngine engine;
    private ConcurrentDatabaseEngine sessions;

    /** What the aborting statement calls: it stays here, holding the engine, until the test lets it go on. */
    public static int hold(final int value) {
        reached.countDown();
        boolean interrupted = false;
        while (true) {
            try {
                BoundedWait.await(release);
                break;
            } catch (final InterruptedException stopped) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return value;
    }

    @AfterEach
    public void tearDown() {
        if (release != null) {
            release.countDown();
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

    private void perform(final SessionContext in, final String sql) {
        final String answered = say(in, sql);
        assertFalse(answered.startsWith("REFUSED"), sql + " => " + answered);
    }

    /** Waits until a thread is queued for the engine's lock; fails where it ends or never gets there. */
    private void awaitQueuedForEngine(final Thread thread) throws InterruptedException {
        for (int attempt = 0; attempt < 30000; attempt++) {
            if (engine.access().engineLock().hasQueuedThread(thread)) {
                return;
            }
            if (!thread.isAlive()) {
                fail("The thread \"" + thread.getName() + "\" ended where it should wait for the engine");
            }
            Thread.sleep(2L);
        }
        fail("The thread \"" + thread.getName() + "\" never came to wait for the engine");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void theAbortAnswersAndTheWaitingRequestIsRefused(final boolean parallelWrites) throws Exception {
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        engine = new DatabaseEngine(config);
        sessions = ConcurrentDatabaseEngine.sharing(engine);
        final SessionContext aborted = sessions.createSession();
        perform(aborted, "CREATE DATABASE d");
        perform(aborted, "CREATE TABLE d.PUBLIC.t (k INT)");
        perform(aborted, "INSERT INTO d.PUBLIC.t VALUES (1)");
        perform(aborted, """
            CREATE FUNCTION d.PUBLIC.hold(x INT) RETURNS INT LANGUAGE JAVA HANDLER = 'H.f' AS $$ class H {
            public static int f(int x) { return dev.frostlake.SharedSessionAbortBesideRequestTest.hold(x); } } $$""");
        perform(aborted, "BEGIN");
        perform(aborted, "INSERT INTO d.PUBLIC.t VALUES (2)");
        final long number = aborted.getSettings().getSessionNumber();

        final DirectConnection connection = new DirectConnection(engine, false);
        final String[] abortAnswer = new String[1];
        final Thread aborting = new Thread(new Runnable() {
            @Override
            public void run() {
                try (final Statement statement = connection.createStatement();
                     final ResultSet rows = statement.executeQuery("SELECT SYSTEM$ABORT_SESSION(" + number
                         + ") FROM (SELECT d.PUBLIC.hold(1) AS h) WHERE h = 1")) {
                    abortAnswer[0] = rows.next() ? rows.getString(1) : "no row";
                } catch (final SQLException | RuntimeException refused) {
                    abortAnswer[0] = "REFUSED " + refused.getMessage();
                }
            }
        }, "aborting connection");
        aborting.setDaemon(true);
        aborting.start();
        BoundedWait.await(reached);

        final String[] requestAnswer = new String[1];
        final Thread waiting = new Thread(new Runnable() {
            @Override
            public void run() {
                requestAnswer[0] = say(aborted, "INSERT INTO d.PUBLIC.t VALUES (3)");
            }
        }, "waiting request");
        waiting.setDaemon(true);
        waiting.start();
        awaitQueuedForEngine(waiting);

        release.countDown();
        BoundedWait.join(aborting, JOIN_MILLIS);
        BoundedWait.join(waiting, JOIN_MILLIS);
        assertEquals("session [" + number + "] terminated.", abortAnswer[0]);
        assertEquals("REFUSED " + SessionDirectory.SESSION_GONE, requestAnswer[0]);
        assertNull(sessions.getSession(aborted.getSessionId()), "the aborted session has ended");
        for (final Transaction open : engine.getTransactionManager().getActiveTransactions()) {
            assertFalse(open.getSessionNumber() != null && open.getSessionNumber().longValue() == number,
                "the aborted session's transaction is rolled back");
        }
        assertEquals("1", say(sessions.createSession(), "SELECT k FROM d.PUBLIC.t ORDER BY k"));
        connection.close();
    }
}
