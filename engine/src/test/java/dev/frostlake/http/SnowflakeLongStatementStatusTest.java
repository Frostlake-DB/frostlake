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
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the Snowflake protocol's query status tells of a statement longer than the query history keeps a text:
 * {@code sqlText} is the statement's first hundred thousand characters, the status and the result being those of
 * the whole statement.
 */
public class SnowflakeLongStatementStatusTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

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
    public void theStatusOfALongStatementTellsItsFirstHundredThousandCharacters() throws Exception {
        final JsonNode opened = send("POST", "/session/v1/login-request?requestId=1",
            "{\"data\":{\"LOGIN_NAME\":\"u\",\"PASSWORD\":\"p\"}}", null);
        final String token = opened.get("data").get("token").asString();
        final StringBuilder literal = new StringBuilder();
        while (literal.length() < 180_000) {
            literal.append("0123456789");
        }
        final String statement = "SELECT LENGTH('" + literal + "') AS n";
        final ObjectNode request = MAPPER.createObjectNode();
        request.put("sqlText", statement);
        request.put("sequenceId", 1);
        final JsonNode ran = send("POST", "/queries/v1/query-request?requestId=a1", request.toString(), token);
        assertTrue(ran.get("success").asBoolean(), String.valueOf(ran.get("message")));
        assertEquals("180000", ran.get("data").get("rowset").get(0).get(0).asString());
        final String id = ran.get("data").get("queryId").asString();

        final JsonNode queries = send("GET", "/monitoring/queries/" + id, null, token).get("data").get("queries");
        assertEquals(1, queries.size());
        assertEquals("SUCCESS", queries.get(0).get("status").asString());
        assertEquals(statement.substring(0, 100_000), queries.get(0).get("sqlText").asString());
    }
}
