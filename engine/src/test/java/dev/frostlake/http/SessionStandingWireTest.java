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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code GET /api/sessions/{id}} tells where a session stands - role, warehouse, database, schema, user - and runs
 * nothing in it, so the session's LAST_QUERY_ID() stays the one of the client's own statement.
 */
public class SessionStandingWireTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient client = HttpClient.newHttpClient();
    private DatabaseHttpServer server;
    private String session;

    @BeforeEach
    public void startServer() throws Exception {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        server = new DatabaseHttpServer(config);
        server.start();
        session = send("POST", "/api/sessions", "{}", 200).get("sessionId").asText();
    }

    @AfterEach
    public void stopServer() {
        server.stop();
    }

    private JsonNode send(final String method, final String path, final String body, final int status)
            throws IOException, InterruptedException {
        final HttpResponse<String> answer = client.send(HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + server.getPort() + path)).header("Content-Type", "application/json")
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, answer.statusCode(), answer.body());
        return MAPPER.readTree(answer.body());
    }

    private String value(final String sql) throws IOException, InterruptedException {
        final JsonNode answer = send("POST", "/api/execute",
            MAPPER.writeValueAsString(MAPPER.createObjectNode().put("sql", sql).put("sessionId", session)), 200);
        assertTrue(answer.get("success").asBoolean(), answer.toString());
        return answer.get("resultSets").get(0).get("rows").get(0).get(0).asText();
    }

    private void assertStandsWhereItsStatementsSay() throws IOException, InterruptedException {
        final JsonNode standing = send("GET", "/api/sessions/" + session, null, 200);
        assertTrue(standing.get("success").asBoolean());
        assertEquals(session, standing.get("sessionId").asText());
        final JsonNode namespace = standing.get("namespace");
        assertEquals(value("SELECT CURRENT_ROLE()"), standing.get("role").asText());
        assertEquals(value("SELECT CURRENT_WAREHOUSE()"), standing.get("warehouse").asText());
        assertEquals(value("SELECT CURRENT_DATABASE()"), namespace.get("database").asText());
        assertEquals(value("SELECT CURRENT_SCHEMA()"), namespace.get("schema").asText());
        assertEquals(value("SELECT CURRENT_USER()"), namespace.get("user").asText());
    }

    @Test
    public void theAnswerIsWhereTheSessionStands() throws Exception {
        assertStandsWhereItsStatementsSay();
        value("CREATE WAREHOUSE standing_wh");
        value("CREATE DATABASE standing_db");
        value("CREATE SCHEMA \"mixed Case\"");
        assertStandsWhereItsStatementsSay();
        value("USE ROLE PUBLIC");
        final JsonNode standing = send("GET", "/api/sessions/" + session, null, 200);
        assertEquals("PUBLIC", standing.get("role").asText());
        // The session keeps its database, though the role does not see it and CURRENT_DATABASE() is NULL.
        assertEquals("STANDING_DB", standing.get("namespace").get("database").asText());
    }

    @Test
    public void nothingRunsInTheSession() throws Exception {
        assertEquals("7", value("SELECT 7"));
        send("GET", "/api/sessions/" + session, null, 200);
        assertEquals("7", value("SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))"));
    }

    @Test
    public void anUnknownSessionIsA404() throws Exception {
        assertTrue(send("GET", "/api/sessions/nobody", null, 404).get("errorMessage").asText().contains("nobody"));
    }
}
