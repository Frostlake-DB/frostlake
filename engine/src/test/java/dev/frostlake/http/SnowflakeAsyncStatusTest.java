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

import dev.frostlake.config.EngineConfig;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An asynchronous statement's status says SUCCESS only once its result can be read: a driver that starts one and
 * asks for its result as soon as the status allows - as {@code GetResultsFromQueryId} does - finds the result
 * there every time. The statement's history row says it ended a moment before its result is kept, and a status
 * read from the row alone sent the driver for a result that was not there yet.
 */
public class SnowflakeAsyncStatusTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int STATEMENTS = 300;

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
        server = new DatabaseHttpServer(config);
        server.start();
        baseUrl = "http://localhost:" + port;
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

    @Test
    public void aResultIsThereAsSoonAsTheStatusSaysSuccess() throws Exception {
        final JsonNode opened = send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"u\",\"PASSWORD\":\"p\"}}", null);
        final String token = opened.get("data").get("token").asString();
        for (int i = 0; i < STATEMENTS; i++) {
            final JsonNode started = send("POST", "/queries/v1/query-request?requestId=a" + i,
                "{\"sqlText\":\"SELECT " + i + "\",\"sequenceId\":" + (i + 1) + ",\"asyncExec\":true}", token);
            final String id = started.get("data").get("queryId").asString();
            String status = "";
            for (int polls = 0; polls < 100000 && !"SUCCESS".equals(status); polls++) {
                final JsonNode queries = send("GET", "/monitoring/queries/" + id, null, token).get("data")
                    .get("queries");
                status = queries.size() == 0 ? "" : queries.get(0).get("status").asString();
            }
            assertEquals("SUCCESS", status, "statement " + i);
            final JsonNode result = send("GET", "/queries/" + id + "/result", null, token);
            assertTrue(result.get("success").asBoolean(), "statement " + i + ": " + result);
        }
    }

    @Test
    public void aResultAskedForWhileItsStatementRunsIsInProgress() throws Exception {
        final JsonNode opened = send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"u\",\"PASSWORD\":\"p\"}}", null);
        final String token = opened.get("data").get("token").asString();
        final JsonNode started = send("POST", "/queries/v1/query-request?requestId=w",
            "{\"sqlText\":\"CALL SYSTEM$WAIT(2)\",\"sequenceId\":1,\"asyncExec\":true}", token);
        final String id = started.get("data").get("queryId").asString();
        // Asked for at once, as a driver that reads an asynchronous query's rows without polling its status does.
        final JsonNode early = send("GET", "/queries/" + id + "/result", null, token);
        assertTrue(early.get("success").asBoolean(), early.toString());
        assertEquals("333334", early.get("code").asString());
        assertEquals(id, early.get("data").get("queryId").asString());
        assertEquals("/queries/" + id + "/result", early.get("data").get("getResultUrl").asString());
        JsonNode result = early;
        for (int polls = 0; polls < 400 && "333334".equals(result.path("code").asString("")); polls++) {
            Thread.sleep(25);
            result = send("GET", "/queries/" + id + "/result", null, token);
        }
        assertTrue(result.get("success").asBoolean(), result.toString());
        assertTrue(result.get("data").has("rowtype"), result.toString());
        // An ID the server never ran is still one it does not know.
        final JsonNode unknown = send("GET", "/queries/01234567-89ab-cdef-0123-456789abcdef/result", null, token);
        assertEquals("002003", unknown.get("code").asString());
    }
}
