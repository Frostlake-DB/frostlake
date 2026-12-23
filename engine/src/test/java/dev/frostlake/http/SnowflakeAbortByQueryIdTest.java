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

package dev.frostlake.http;

import dev.frostlake.BoundedWait;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.metastore.QueryHistory;
import dev.frostlake.types.StringType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A driver that knows the query ID of the statement it cancels names it in the address,
 * {@code POST /queries/<id>/abort-request}, and sends no body. The statement that runs under that ID ends, in
 * whichever session of the user it runs; an asynchronous statement still waiting for its session ends before it
 * runs; an ID nothing runs under any more, and another user's statement, are left alone. The cancel is answered
 * the same in each case.
 */
public class SnowflakeAbortByQueryIdTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PASSWORD = "Right-Passw0rd-123";
    private static final String CANCELED = "SQL execution canceled";
    private static final String DONE = "{\"data\":null,\"code\":null,\"message\":null,\"success\":true}";

    private final HttpClient client = HttpClient.newHttpClient();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private DatabaseHttpServer server;
    private String baseUrl;

    @BeforeEach
    public void startServer() throws IOException {
        final int port;
        try (final ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        server = new DatabaseHttpServer(config);
        server.start();
        baseUrl = "http://localhost:" + port;
        final ConcurrentDatabaseEngine engine = server.getEngine();
        for (final String sql : new String[] {
            "CREATE DATABASE ABQ_DB",
            "CREATE TABLE ABQ_DB.PUBLIC.T (A INT)",
            "INSERT INTO ABQ_DB.PUBLIC.T VALUES (7)",
            "CREATE ROLE WRITER",
            "GRANT USAGE ON DATABASE ABQ_DB TO ROLE WRITER",
            "GRANT USAGE ON SCHEMA ABQ_DB.PUBLIC TO ROLE WRITER",
            "GRANT SELECT, INSERT ON TABLE ABQ_DB.PUBLIC.T TO ROLE WRITER",
            "CREATE USER ALICE PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = WRITER",
            "GRANT ROLE WRITER TO USER ALICE",
            "CREATE USER BOB PASSWORD = '" + PASSWORD + "'",
        }) {
            assertTrue(engine.execute(sql, engine.getOrCreateSession("setup")).isSuccess(), sql);
        }
        engine.getEngine().getFunctionRegistry().register(new BuiltInFunction("FL_HOLD_OPEN", StringType.VARCHAR) {
            @Override
            public Object evaluate(final List<Object> args) {
                entered.countDown();
                try {
                    BoundedWait.await(release);
                } catch (final InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return "held";
            }

            @Override
            public int getMinArgCount() {
                return 0;
            }

            @Override
            public int getMaxArgCount() {
                return 0;
            }
        });
    }

    @AfterEach
    public void stopServer() {
        release.countDown();
        if (server != null) {
            server.stop();
        }
    }

    private HttpResponse<String> exchange(final String method, final String path, final String body,
                                          final String token) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
            .header("Accept", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        if (token != null) {
            request.header("Authorization", "Snowflake Token=\"" + token + "\"");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode send(final String method, final String path, final String body, final String token)
            throws Exception {
        return MAPPER.readTree(exchange(method, path, body, token).body());
    }

    private String login(final String user) throws Exception {
        final JsonNode opened = send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"" + user + "\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null);
        assertTrue(opened.get("success").asBoolean(), opened.toString());
        return opened.get("data").get("token").asString();
    }

    /** Submits a statement asynchronously; its query ID. */
    private String submit(final String sql, final String token) throws Exception {
        final JsonNode started = send("POST", "/queries/v1/query-request?requestId=" + System.nanoTime(),
            "{\"sqlText\":\"" + sql + "\",\"sequenceId\":1,\"asyncExec\":true}", token);
        assertEquals("333334", started.get("code").asString(), started.toString());
        return started.get("data").get("queryId").asString();
    }

    /** A statement's answer, sent and waited for. */
    private JsonNode run(final String sql, final String token) throws Exception {
        return send("POST", "/queries/v1/query-request?requestId=" + System.nanoTime(),
            "{\"sqlText\":\"" + sql + "\",\"sequenceId\":1,"
            + "\"parameters\":{\"JDBC_QUERY_RESULT_FORMAT\":\"JSON\"}}", token);
    }

    /** The cancel as the driver sends it: the query ID in the address, no body. Its answer is the same always. */
    private void abort(final String queryId, final String token) throws Exception {
        final HttpResponse<String> answer = exchange("POST", "/queries/" + queryId + "/abort-request", null, token);
        assertEquals(200, answer.statusCode());
        assertEquals(DONE, answer.body());
    }

    /** A query's status row once it no longer runs. */
    private JsonNode ended(final String queryId, final String token) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (true) {
            final JsonNode queries = send("GET", "/monitoring/queries/" + queryId, null, token).get("data")
                .get("queries");
            if (queries.size() == 1 && !"RUNNING".equals(queries.get(0).get("status").asString())) {
                return queries.get(0);
            }
            if (System.nanoTime() > deadline) {
                fail("the statement never ended: " + queries);
            }
            Thread.yield();
        }
    }

    private void assertCanceled(final JsonNode status) {
        assertEquals("FAILED_WITH_ERROR", status.get("status").asString(), status.toString());
        assertEquals("FAILED", status.get("state").asString(), status.toString());
        assertEquals(CANCELED, status.get("errorMessage").asString(), status.toString());
    }

    private String rowsOfT(final String token) throws Exception {
        final JsonNode rows = run("SELECT A FROM ABQ_DB.PUBLIC.T ORDER BY A", token);
        assertTrue(rows.get("success").asBoolean(), rows.toString());
        return rows.get("data").get("rowset").toString();
    }

    @Test
    public void theCancelThatNamesARunningAsynchronousStatementEndsIt() throws Exception {
        final String alice = login("ALICE");
        final String id = submit("SELECT FL_HOLD_OPEN()", alice);
        BoundedWait.await(entered);

        abort(id, alice);

        release.countDown();
        assertCanceled(ended(id, alice));
        assertEquals("[[\"7\"]]", rowsOfT(alice), "the session runs its next statement");
    }

    @Test
    public void theCancelOfAnAsynchronousStatementThatWaitsForItsSessionEndsItBeforeItRuns() throws Exception {
        final String alice = login("ALICE");
        final String held = submit("SELECT FL_HOLD_OPEN()", alice);
        BoundedWait.await(entered);
        // Behind the held statement: a session runs one request at a time.
        final String waiting = submit("INSERT INTO ABQ_DB.PUBLIC.T VALUES (8)", alice);

        abort(waiting, alice);

        release.countDown();
        assertEquals("SUCCESS", ended(held, alice).get("status").asString(), "the statement not named runs on");
        final JsonNode canceled = ended(waiting, alice);
        assertCanceled(canceled);
        assertEquals(604, canceled.get("errorCode").asInt(), canceled.toString());
        assertEquals("[[\"7\"]]", rowsOfT(alice), "the canceled statement wrote nothing");
    }

    @Test
    public void theSameUserCancelsAStatementAnotherSessionRunsAndWaitsFor() throws Exception {
        final String alice = login("ALICE");
        final AtomicReference<JsonNode> answer = new AtomicReference<JsonNode>();
        final Thread running = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    answer.set(SnowflakeAbortByQueryIdTest.this.run("SELECT FL_HOLD_OPEN() AS HELD", alice));
                } catch (final Exception failed) {
                    throw new IllegalStateException(failed);
                }
            }
        });
        running.setDaemon(true);
        running.start();
        BoundedWait.await(entered);
        String id = null;
        for (final QueryHistory query : server.getEngine().getEngine().getExecutor().getQueryHistoryTracker()
                .getRunning()) {
            if (query.getQueryText().contains("FL_HOLD_OPEN")) {
                id = query.getQueryId();
            }
        }
        assertNotNull(id, "the held statement runs under a query ID");

        abort(id, login("ALICE"));

        release.countDown();
        BoundedWait.join(running);
        assertNotNull(answer.get());
        assertFalse(answer.get().get("success").asBoolean(), answer.get().toString());
        assertEquals("000604", answer.get().get("code").asString());
        assertEquals(CANCELED, answer.get().get("message").asString());
    }

    @Test
    public void anotherUsersCancelLeavesTheStatementRunning() throws Exception {
        final String alice = login("ALICE");
        final String id = submit("SELECT FL_HOLD_OPEN()", alice);
        BoundedWait.await(entered);

        abort(id, login("BOB"));

        release.countDown();
        assertEquals("SUCCESS", ended(id, alice).get("status").asString());
        assertEquals("held", send("GET", "/queries/" + id + "/result", null, alice).get("data").get("rowset").get(0)
            .get(0).asString());
    }

    @Test
    public void theCancelOfAStatementAnsweredMeanwhileCancelsNothing() throws Exception {
        final String alice = login("ALICE");
        final JsonNode earlier = run("SELECT A FROM ABQ_DB.PUBLIC.T", alice);
        assertTrue(earlier.get("success").asBoolean(), earlier.toString());
        final String id = submit("SELECT FL_HOLD_OPEN()", alice);
        BoundedWait.await(entered);

        abort(earlier.get("data").get("queryId").asString(), alice);
        abort("no-query-id-at-all", alice);

        release.countDown();
        assertEquals("SUCCESS", ended(id, alice).get("status").asString());
    }

    @Test
    public void onlyAPostOfALiveSessionCancels() throws Exception {
        final String alice = login("ALICE");
        final String id = submit("SELECT FL_HOLD_OPEN()", alice);
        BoundedWait.await(entered);

        assertEquals(405, exchange("GET", "/queries/" + id + "/abort-request", null, alice).statusCode());
        final JsonNode unknown = send("POST", "/queries/" + id + "/abort-request", null, "no-such-session");
        assertFalse(unknown.get("success").asBoolean(), unknown.toString());
        assertEquals("390112", unknown.get("code").asString());
        final JsonNode unsigned = send("POST", "/queries/" + id + "/abort-request", null, null);
        assertEquals("390112", unsigned.get("code").asString(), unsigned.toString());

        release.countDown();
        assertEquals("SUCCESS", ended(id, alice).get("status").asString());
    }
}
