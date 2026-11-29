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

import dev.frostlake.ConcurrentDatabaseEngine;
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
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With {@code http.authentication=password} the two endpoints that answered whoever asked ask who is asking: a
 * REST result handle is answered to the user whose session ran its operation and to nobody else, and a stage
 * file's URL to a user who signs in and may see the stage. Without a name and a password both answer 401.
 */
public class SignedInEndpointsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PASSWORD = "Right-Passw0rd-123";

    @TempDir
    private Path work;

    private final HttpClient client = HttpClient.newHttpClient();
    private DatabaseHttpServer server;
    private String baseUrl;

    @BeforeEach
    public void startServer() throws IOException {
        final int port;
        try (final ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final Path source = work.resolve("f.txt");
        Files.write(source, "staged\n".getBytes(StandardCharsets.UTF_8));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, "password");
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        server = new DatabaseHttpServer(config);
        server.start();
        baseUrl = "http://localhost:" + port;
        final ConcurrentDatabaseEngine engine = server.getEngine();
        for (final String sql : new String[] {
            "CREATE DATABASE SIGN_DB",
            "CREATE STAGE SIGN_DB.PUBLIC.ST",
            "PUT 'file://" + source + "' @SIGN_DB.PUBLIC.ST AUTO_COMPRESS = FALSE",
            "CREATE ROLE READER",
            "GRANT USAGE ON DATABASE SIGN_DB TO ROLE READER",
            "GRANT USAGE ON SCHEMA SIGN_DB.PUBLIC TO ROLE READER",
            "GRANT READ ON STAGE SIGN_DB.PUBLIC.ST TO ROLE READER",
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

    private static String basic(final String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> get(final String path, final String authorization) throws Exception {
        final HttpRequest.Builder request = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
            .header("Accept", "application/json").GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    public void aRestResultIsAnsweredToItsUserAlone() throws Exception {
        final HttpResponse<String> accepted = get("/api/v2/databases?asyncExec=true", basic("ALICE"));
        assertEquals(202, accepted.statusCode(), accepted.body());
        final JsonNode handle = MAPPER.readTree(accepted.body()).get("result_handler");
        final String path = "/api/v2/results/" + handle.asString();

        assertEquals(401, get(path, null).statusCode());
        final HttpResponse<String> others = get(path, basic("BOB"));
        assertEquals(404, others.statusCode(), others.body());
        assertEquals("390404", MAPPER.readTree(others.body()).get("code").asString());

        HttpResponse<String> own = get(path, basic("ALICE"));
        for (int i = 0; i < 200 && own.statusCode() == 202; i++) {
            Thread.sleep(25);
            own = get(path, basic("ALICE"));
        }
        assertEquals(200, own.statusCode(), own.body());
        assertTrue(own.body().contains("SIGN_DB"), own.body());
    }

    @Test
    public void aStageFileIsServedToAUserWhoMaySeeItsStage() throws Exception {
        final String path = "/api/files/SIGN_DB/PUBLIC/ST/f.txt";
        final HttpResponse<String> anonymous = get(path, null);
        assertEquals(401, anonymous.statusCode(), anonymous.body());
        assertTrue(anonymous.headers().firstValue("WWW-Authenticate").isPresent());
        assertEquals(401, get(path, "Basic " + Base64.getEncoder().encodeToString(
            "ALICE:wrong".getBytes(StandardCharsets.UTF_8))).statusCode());
        final HttpResponse<String> denied = get(path, basic("BOB"));
        assertEquals(403, denied.statusCode(), denied.body());
        final HttpResponse<String> served = get(path, basic("ALICE"));
        assertEquals(200, served.statusCode(), served.body());
        assertEquals("staged\n", served.body());
    }
}
