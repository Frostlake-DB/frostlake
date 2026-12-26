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

import dev.frostlake.LiveSnowflake;
import dev.frostlake.config.EngineConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The Python connector from version 5, which takes no directory for a stage, moves files through the server's object
 * store as Google Cloud Storage's, and so does the Go driver what it downloads: over plain HTTP, the requests written
 * here as those drivers send them. Engine only: the server under test is the local one.
 */
public class StageObjectsByAddressTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    private Path work;
    private DatabaseHttpServer server;
    private String root;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    public void startServer() throws IOException {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        root = "http://127.0.0.1:" + port;
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        server = new DatabaseHttpServer(config);
        server.start();
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    public void thePythonConnectorSendsAndFetchesFilesThroughTheServer() throws Exception {
        final String token = login("PythonConnector", "5.2.0");
        run(token, "CREATE DATABASE soa_db");
        run(token, "CREATE STAGE soa_db.public.st");
        final JsonNode put = run(token, "PUT 'file:///tmp/a*.csv' @soa_db.public.st/d AUTO_COMPRESS = FALSE");
        assertTrue(put.path("encryptionMaterial").isNull(), put.toString());
        final JsonNode stage = put.path("stageInfo");
        assertEquals("GCS|" + root + "/stage-objects|false", stage.path("locationType").asString() + "|"
            + stage.path("endPoint").asString() + "|" + stage.path("isClientSideEncrypted").asBoolean());
        assertTrue(!stage.path("creds").path("GCS_ACCESS_TOKEN").asString().isEmpty(), stage.toString());
        final String file = stage.path("endPoint").asString() + "/" + stage.path("location").asString()
            + "a%201+.csv";
        assertEquals(404, send("HEAD", file, null).statusCode());
        assertEquals(200, send("PUT", file, "1234567890", "x-goog-if-generation-match", "0",
            "x-goog-meta-sfc-digest", "dg").statusCode());
        assertEquals(200, send("HEAD", file, null).statusCode());
        // Another client's file of that name is not written over where the upload is to make a new one.
        assertEquals(412, send("PUT", file, "other", "x-goog-if-generation-match", "0").statusCode());

        final JsonNode get = run(token, "GET @soa_db.public.st 'file:///tmp/'");
        assertEquals("[\"d/a 1+.csv\"]|[]|[]", get.path("src_locations") + "|" + get.path("presignedUrls") + "|"
            + get.path("encryptionMaterial"));
        final String fetched = get.path("stageInfo").path("endPoint").asString() + "/"
            + get.path("stageInfo").path("location").asString() + "d/a%201+.csv";
        final HttpResponse<String> whole = send("GET", fetched, null);
        assertEquals("200|1234567890|dg", whole.statusCode() + "|" + whole.body() + "|"
            + whole.headers().firstValue("x-goog-meta-sfc-digest").orElse(null));
        assertEquals("200|1234567890", part(fetched, "bytes=20-30"));
        assertEquals("206|bytes 2-4/10|345", part(fetched, "bytes=2-4"));
        assertEquals("206|bytes 7-9/10|890", part(fetched, "bytes=7-"));
        assertEquals("206|bytes 8-9/10|90", part(fetched, "bytes=8-99"));
    }

    @Test
    public void anEarlierPythonConnectorIsGivenTheDirectory() throws Exception {
        final String token = login("PythonConnector", "4.7.2");
        run(token, "CREATE DATABASE soa_db");
        run(token, "CREATE STAGE soa_db.public.st");
        assertEquals("LOCAL_FS", run(token, "GET @soa_db.public.st 'file:///tmp/'").path("stageInfo")
            .path("locationType").asString());
    }

    @Test
    public void theGoDriverIsToldWhereEachFileItFetchesIs() throws Exception {
        final String token = login("Go", "1.19.1");
        run(token, "CREATE DATABASE soa_db");
        run(token, "CREATE STAGE soa_db.public.st");
        final JsonNode put = run(token, "PUT 'file:///tmp/a.csv' @soa_db.public.st/d AUTO_COMPRESS = FALSE")
            .path("stageInfo");
        assertEquals("LOCAL_FS", put.path("locationType").asString());
        final Path directory = Path.of(put.path("location").asString());
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("s p+é.csv"), "ab");
        final JsonNode get = run(token, "GET @soa_db.public.st 'file:///tmp/'");
        assertEquals("GCS", get.path("stageInfo").path("locationType").asString());
        assertEquals(1, get.path("presignedUrls").size());
        final String address = get.path("presignedUrls").path(0).asString();
        assertTrue(address.startsWith(root + "/stage-objects/") && address.endsWith("/d/s%20p%2B%C3%A9.csv"), address);
        assertEquals(200, send("HEAD", address, null).statusCode());
        assertEquals("ab", send("GET", address, null).body());
    }

    private String part(final String address, final String range) throws Exception {
        final HttpResponse<String> answer = send("GET", address, null, "Range", range);
        final String written = answer.headers().firstValue("Content-Range").orElse(null);
        return answer.statusCode() + "|" + (written == null ? "" : written + "|") + answer.body();
    }

    private HttpResponse<String> send(final String method, final String address, final String body,
                                      final String... headers) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(address)).method(method, body == null
            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String login(final String driver, final String version) throws Exception {
        return post("/session/v1/login-request", "", "{\"data\":{\"CLIENT_APP_ID\":\"" + driver
            + "\",\"CLIENT_APP_VERSION\":\"" + version + "\",\"LOGIN_NAME\":\"u\",\"PASSWORD\":\"p\"}}")
            .path("data").path("token").asString();
    }

    private JsonNode run(final String token, final String sql) throws Exception {
        final JsonNode answer = post("/queries/v1/query-request", token, "{\"sqlText\":\"" + sql + "\"}");
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        return answer.path("data");
    }

    private JsonNode post(final String path, final String token, final String body) throws Exception {
        return MAPPER.readTree(send("POST", root + path, body, "Content-Type", "application/json", "Authorization",
            "Snowflake Token=\"" + token + "\"").body());
    }
}
