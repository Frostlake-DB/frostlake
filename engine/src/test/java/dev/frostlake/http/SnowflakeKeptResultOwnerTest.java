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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the endpoints Snowflake's drivers use keep under a query ID - the result of a statement on its own, of each
 * statement of a text of several, an asynchronous statement's result and its status - is answered to the user whose
 * session ran the query and to nobody else: a query ID is no secret, and another user's is answered as one the
 * server does not know, {@code Query '<id>' does not exist or not authorized.} The same user reads it from another
 * session.
 */
public class SnowflakeKeptResultOwnerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PASSWORD = "Right-Passw0rd-123";

    private final HttpClient client = HttpClient.newHttpClient();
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
            "CREATE DATABASE OWN_DB",
            "CREATE TABLE OWN_DB.PUBLIC.T (A INT)",
            "INSERT INTO OWN_DB.PUBLIC.T VALUES (7)",
            "CREATE ROLE READER",
            "GRANT USAGE ON DATABASE OWN_DB TO ROLE READER",
            "GRANT USAGE ON SCHEMA OWN_DB.PUBLIC TO ROLE READER",
            "GRANT SELECT ON TABLE OWN_DB.PUBLIC.T TO ROLE READER",
            "CREATE USER ALICE PASSWORD = '" + PASSWORD + "' DEFAULT_ROLE = READER",
            "GRANT ROLE READER TO USER ALICE",
            "CREATE USER BOB PASSWORD = '" + PASSWORD + "'",
        }) {
            assertTrue(engine.execute(sql, engine.getOrCreateSession("setup")).isSuccess(), sql);
        }
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    private JsonNode send(final String method, final String path, final String body, final String token)
            throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Snowflake Token=\"" + token + "\"");
        }
        return MAPPER.readTree(client.send(request.build(), HttpResponse.BodyHandlers.ofString()).body());
    }

    private String login(final String user) throws Exception {
        final JsonNode opened = send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"" + user + "\",\"PASSWORD\":\"" + PASSWORD + "\"}}", null);
        assertTrue(opened.get("success").asBoolean(), opened.toString());
        return opened.get("data").get("token").asString();
    }

    private void assertNoSuchQuery(final String id, final String token) throws Exception {
        final JsonNode refused = send("GET", "/queries/" + id + "/result", null, token);
        assertFalse(refused.get("success").asBoolean(), refused.toString());
        assertEquals("002003", refused.get("code").asString());
        assertEquals("SQL compilation error:\nQuery '" + id + "' does not exist or not authorized.",
            refused.get("message").asString());
        final JsonNode status = send("GET", "/monitoring/queries/" + id, null, token);
        assertEquals(0, status.get("data").get("queries").size(), status.toString());
    }

    @Test
    public void aResultOfSeveralIsAnsweredToItsUserAlone() throws Exception {
        final String alice = login("ALICE");
        final JsonNode parent = send("POST", "/queries/v1/query-request?requestId=2",
            "{\"sqlText\":\"SELECT A FROM OWN_DB.PUBLIC.T; SELECT 2\",\"sequenceId\":1,"
            + "\"parameters\":{\"MULTI_STATEMENT_COUNT\":2,\"JDBC_QUERY_RESULT_FORMAT\":\"JSON\"}}", alice);
        assertTrue(parent.get("success").asBoolean(), parent.toString());
        final String parentId = parent.get("data").get("queryId").asString();
        final String[] ids = parent.get("data").get("resultIds").asString().split(",");
        assertEquals(2, ids.length);

        final String bob = login("BOB");
        assertNoSuchQuery(ids[0], bob);
        assertNoSuchQuery(ids[1], bob);
        assertNoSuchQuery(parentId, bob);

        final JsonNode own = send("GET", "/queries/" + ids[0] + "/result", null, alice);
        assertTrue(own.get("success").asBoolean(), own.toString());
        final JsonNode again = send("GET", "/queries/" + ids[0] + "/result", null, login("ALICE"));
        assertTrue(again.get("success").asBoolean(), "the same user from another session: " + again);
        assertEquals(1, send("GET", "/monitoring/queries/" + ids[0], null, alice).get("data").get("queries").size());
    }

    @Test
    public void aStatementOnItsOwnIsAnsweredToItsUserAlone() throws Exception {
        final String alice = login("ALICE");
        final JsonNode ran = send("POST", "/queries/v1/query-request?requestId=5",
            "{\"sqlText\":\"SELECT A FROM OWN_DB.PUBLIC.T\",\"sequenceId\":1,"
            + "\"parameters\":{\"JDBC_QUERY_RESULT_FORMAT\":\"JSON\"}}", alice);
        assertTrue(ran.get("success").asBoolean(), ran.toString());
        final String id = ran.get("data").get("queryId").asString();
        assertNoSuchQuery(id, login("BOB"));
        final JsonNode own = send("GET", "/queries/" + id + "/result", null, alice);
        assertTrue(own.get("success").asBoolean(), own.toString());
        assertEquals("7", own.get("data").get("rowset").get(0).get(0).asString());
    }

    @Test
    public void anAsynchronousResultIsAnsweredToItsUserAlone() throws Exception {
        final String alice = login("ALICE");
        final JsonNode started = send("POST", "/queries/v1/query-request?requestId=3",
            "{\"sqlText\":\"SELECT A FROM OWN_DB.PUBLIC.T\",\"sequenceId\":1,\"asyncExec\":true}", alice);
        final String id = started.get("data").get("queryId").asString();
        String status = "";
        for (int i = 0; i < 200 && !"SUCCESS".equals(status); i++) {
            final JsonNode queries = send("GET", "/monitoring/queries/" + id, null, alice).get("data").get("queries");
            status = queries.size() == 0 ? "" : queries.get(0).get("status").asString();
            if (!"SUCCESS".equals(status)) {
                Thread.sleep(25);
            }
        }
        assertEquals("SUCCESS", status);
        assertNoSuchQuery(id, login("BOB"));
        final JsonNode own = send("GET", "/queries/" + id + "/result", null, alice);
        assertTrue(own.get("success").asBoolean(), own.toString());
    }

    /**
     * While an asynchronous statement runs, the user who started it is told it is in progress, and to anyone else
     * its ID names no query.
     */
    @Test
    public void anAsynchronousStatementStillRunningIsInProgressToItsUserAlone() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        server.getEngine().getEngine().getFunctionRegistry().register(
            new BuiltInFunction("FL_HOLD_OPEN", StringType.VARCHAR) {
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
        final String alice = login("ALICE");
        final String bob = login("BOB");
        final JsonNode started = send("POST", "/queries/v1/query-request?requestId=6",
            "{\"sqlText\":\"SELECT FL_HOLD_OPEN()\",\"sequenceId\":1,\"asyncExec\":true}", alice);
        final String id = started.get("data").get("queryId").asString();
        try {
            BoundedWait.await(entered);
            final JsonNode own = send("GET", "/queries/" + id + "/result", null, alice);
            assertEquals("333334", own.get("code").asString(), own.toString());
            assertEquals(id, own.get("data").get("queryId").asString());
            final JsonNode running = send("GET", "/monitoring/queries/" + id, null, alice).get("data").get("queries");
            assertEquals(1, running.size(), running.toString());
            assertEquals("RUNNING", running.get(0).get("status").asString());
            assertNoSuchQuery(id, bob);
        } finally {
            release.countDown();
        }
        String status = "";
        for (int i = 0; i < 200 && !"SUCCESS".equals(status); i++) {
            final JsonNode queries = send("GET", "/monitoring/queries/" + id, null, alice).get("data").get("queries");
            status = queries.size() == 0 ? "" : queries.get(0).get("status").asString();
            if (!"SUCCESS".equals(status)) {
                Thread.sleep(25);
            }
        }
        assertEquals("SUCCESS", status);
        assertEquals("held", send("GET", "/queries/" + id + "/result", null, alice).get("data").get("rowset").get(0)
            .get(0).asString());
    }

    @Test
    public void aRefusedAsynchronousStatementIsToldToItsUserAlone() throws Exception {
        final String alice = login("ALICE");
        final JsonNode started = send("POST", "/queries/v1/query-request?requestId=4",
            "{\"sqlText\":\"SELECT A FROM OWN_DB.PUBLIC.NO_SUCH_T\",\"sequenceId\":1,\"asyncExec\":true}", alice);
        final String id = started.get("data").get("queryId").asString();
        String status = "";
        for (int i = 0; i < 200 && !"FAILED_WITH_ERROR".equals(status); i++) {
            final JsonNode queries = send("GET", "/monitoring/queries/" + id, null, alice).get("data").get("queries");
            status = queries.size() == 0 ? "" : queries.get(0).get("status").asString();
            if (!"FAILED_WITH_ERROR".equals(status)) {
                Thread.sleep(25);
            }
        }
        assertEquals("FAILED_WITH_ERROR", status);
        assertNoSuchQuery(id, login("BOB"));
    }
}
