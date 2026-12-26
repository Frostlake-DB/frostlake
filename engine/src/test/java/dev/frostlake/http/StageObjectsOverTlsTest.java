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
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Over TLS every driver moves files through the server's object store, at the address it reached the server at, without
 * a scheme, which a driver reaches over HTTPS. A request a proxy speaks for is given the stage's directory.
 */
public class StageObjectsOverTlsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String STORE_PASSWORD = "frostlake";

    @TempDir
    private Path work;
    private DatabaseHttpServer server;
    private SSLContext trusting;

    @BeforeEach
    public void startServer() throws Exception {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        final Path keystore = work.resolve("server.p12");
        final Process keytool = new ProcessBuilder(
            Paths.get(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias",
            "frostlake", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost",
            "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-keystore", keystore.toString(), "-storetype", "PKCS12",
            "-storepass", STORE_PASSWORD, "-keypass", STORE_PASSWORD).redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertEquals(0, keytool.waitFor());
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(freePort()));
        config.setProperty(EngineConfig.PROP_HTTP_TLS_PORT, String.valueOf(freePort()));
        config.setProperty(EngineConfig.PROP_HTTP_TLS_KEYSTORE, keystore.toString());
        config.setProperty(EngineConfig.PROP_HTTP_TLS_KEYSTORE_PASSWORD, STORE_PASSWORD);
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        server = new DatabaseHttpServer(config);
        server.start();
        trusting = trusting(keystore);
    }

    @AfterEach
    public void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    public void anyDriverIsGivenTheObjectStoreOverTls() throws IOException {
        final String token = login("Go", "1.19.1");
        run(token, "CREATE DATABASE tls_db", null);
        run(token, "CREATE STAGE tls_db.public.st", null);
        final JsonNode stage = run(token, "PUT 'file:///tmp/h.csv' @tls_db.public.st", null).path("stageInfo");
        assertEquals("S3", stage.path("locationType").asString());
        assertEquals("127.0.0.1:" + server.getTlsPort() + "/stage-objects", stage.path("endPoint").asString());
        // The store answers there, over TLS.
        final HttpsURLConnection head = open("/stage-objects/" + stage.path("location").asString() + "h.csv");
        head.setRequestMethod("HEAD");
        assertEquals(404, head.getResponseCode());
    }

    @Test
    public void aRequestAProxySpeaksForIsGivenTheStagesDirectory() throws IOException {
        final String token = login(".NET", "6.5.0");
        run(token, "CREATE DATABASE tls_db", null);
        run(token, "CREATE STAGE tls_db.public.st", null);
        assertEquals("LOCAL_FS", run(token, "PUT 'file:///tmp/h.csv' @tls_db.public.st", "https")
            .path("stageInfo").path("locationType").asString());
    }

    private String login(final String client, final String version) throws IOException {
        return post("/session/v1/login-request", null, "{\"data\":{\"CLIENT_APP_ID\":\"" + client
            + "\",\"CLIENT_APP_VERSION\":\"" + version + "\",\"LOGIN_NAME\":\"u\",\"PASSWORD\":\"p\"}}", null)
            .path("data").path("token").asString();
    }

    /** A statement's answer; {@code forwarded} names the scheme a proxy says the client used, or null for none. */
    private JsonNode run(final String token, final String sql, final String forwarded) throws IOException {
        final JsonNode answer = post("/queries/v1/query-request", token, "{\"sqlText\":\"" + sql + "\"}", forwarded);
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        return answer.path("data");
    }

    private JsonNode post(final String path, final String token, final String body, final String forwarded)
            throws IOException {
        final HttpsURLConnection request = open(path);
        request.setRequestMethod("POST");
        request.setDoOutput(true);
        request.setRequestProperty("Content-Type", "application/json");
        if (token != null) {
            request.setRequestProperty("Authorization", "Snowflake Token=\"" + token + "\"");
        }
        if (forwarded != null) {
            request.setRequestProperty("X-Forwarded-Proto", forwarded);
        }
        try (OutputStream out = request.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        try (InputStream in = request.getInputStream()) {
            return MAPPER.readTree(in.readAllBytes());
        }
    }

    private HttpsURLConnection open(final String path) throws IOException {
        final HttpsURLConnection connection = (HttpsURLConnection) URI.create("https://127.0.0.1:"
            + server.getTlsPort() + path).toURL().openConnection();
        connection.setSSLSocketFactory(trusting.getSocketFactory());
        return connection;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** A TLS context that trusts the certificate a keystore holds. */
    private static SSLContext trusting(final Path keystore) throws Exception {
        final KeyStore trust = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            trust.load(in, STORE_PASSWORD.toCharArray());
        }
        final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}
