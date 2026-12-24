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

package dev.frostlake.http.streaming;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.DatabaseHttpServer;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A server on a free port with a database {@code SDB} to stream into, and a plain HTTP client that speaks the
 * Snowpipe Streaming REST API to it.
 */
abstract class StreamingEndpointTestBase {

    protected static final ObjectMapper MAPPER = new ObjectMapper();
    protected static final String NDJSON = "application/x-ndjson";
    protected static final String JSON = "application/json";
    /** The channels of the pipes in {@code SDB.PUBLIC}. */
    protected static final String PIPES = "/v2/streaming/databases/sdb/schemas/public/pipes/";
    /** The rows of the pipes in {@code SDB.PUBLIC}. */
    protected static final String DATA = "/v2/streaming/data/databases/sdb/schemas/public/pipes/";

    @TempDir
    protected Path work;

    protected final HttpClient client = HttpClient.newHttpClient();
    protected DatabaseHttpServer server;
    protected String baseUrl;

    /** The configuration the server starts on: a free port, and the stages under the test's own directory. */
    protected EngineConfig config() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        return config;
    }

    @BeforeEach
    public void startServer() throws IOException {
        start();
        sql("CREATE DATABASE IF NOT EXISTS SDB");
    }

    /** Starts a server on {@link #config}. */
    protected void start() throws IOException {
        server = new DatabaseHttpServer(config());
        server.start();
        baseUrl = "http://localhost:" + server.getPort();
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    /** Runs statements in the engine, each of which has to succeed. */
    protected void sql(final String... statements) {
        final ConcurrentDatabaseEngine engine = server.getEngine();
        final SessionContext session = engine.getOrCreateSession("streaming-test");
        for (final String statement : statements) {
            final ExecutionResult result = engine.execute(statement, session);
            assertTrue(result.isSuccess(), statement + ": " + result.getErrorMessage());
        }
    }

    /** A query's rows, each as its values joined by a bar, a NULL written {@code NULL}. */
    protected List<String> rows(final String query) {
        final ConcurrentDatabaseEngine engine = server.getEngine();
        final ResultSet result = engine.executeQuery(query, engine.getOrCreateSession("streaming-test"));
        final List<String> rows = new ArrayList<>();
        for (final Row row : result.getRows()) {
            final StringBuilder text = new StringBuilder();
            for (int i = 0; i < row.size(); i++) {
                text.append(i == 0 ? "" : "|").append(row.getValue(i) == null ? "NULL" : row.getValue(i).toString());
            }
            rows.add(text.toString());
        }
        return rows;
    }

    /** Sends a request: a body of a media type, or none where the type is null, and headers as name and value. */
    protected HttpResponse<String> send(final String method, final String path, final String contentType,
                                        final String body, final String... headers) throws Exception {
        return sendBytes(method, path, contentType, body == null ? null : body.getBytes(StandardCharsets.UTF_8),
            headers);
    }

    /** As {@link #send}, the body given as bytes. */
    protected HttpResponse<String> sendBytes(final String method, final String path, final String contentType,
                                             final byte[] body, final String... headers) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        for (int i = 0; i + 1 < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A response's JSON body. */
    protected static JsonNode json(final HttpResponse<String> response) {
        return MAPPER.readTree(response.body());
    }

    /** Asserts an error answer: its status, its code and its whole sentence. */
    protected static void assertRefused(final int status, final String code, final String message,
                                        final HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(code, json(response).path("code").asString(), response.body());
        assertEquals(message, json(response).path("message").asString(), response.body());
    }

    /** Opens a channel of a pipe in {@code SDB.PUBLIC} and answers its first continuation token. */
    protected String open(final String pipe, final String channel) throws Exception {
        final HttpResponse<String> opened = send("PUT", PIPES + pipe + "/channels/" + channel, JSON, "{}");
        assertEquals(200, opened.statusCode(), opened.body());
        return json(opened).path("next_continuation_token").asString();
    }

    /** Appends rows to a channel under a continuation token and an offset token, and answers the next token. */
    protected String append(final String pipe, final String channel, final String token, final String offsetToken,
                            final String... rows) throws Exception {
        final HttpResponse<String> appended = send("POST", DATA + pipe + "/channels/" + channel
            + "/rows?continuationToken=" + token + (offsetToken == null ? "" : "&offsetToken=" + offsetToken),
            NDJSON, String.join("\n", rows) + "\n");
        assertEquals(200, appended.statusCode(), appended.body());
        return json(appended).path("next_continuation_token").asString();
    }

    /** A channel's status, as the bulk status of its pipe answers it; a missing node where it answers none. */
    protected JsonNode status(final String pipe, final String channel) throws Exception {
        final HttpResponse<String> status = send("POST", PIPES + pipe + ":bulk-channel-status", JSON,
            "{\"channel_names\":[\"" + channel + "\"]}");
        assertEquals(200, status.statusCode(), status.body());
        return json(status).path("channel_statuses").path(channel);
    }
}
