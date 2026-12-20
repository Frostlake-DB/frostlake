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
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The files of Snowflake's JDBC driver travel through the server: a PUT's enter the stage whole or not at all, a GET's
 * are the stage's at the time they are asked for, and nobody without the statement's answer reaches either. Engine
 * only: the server under test is the local one.
 */
public class StageObjectTransferTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    private Path work;
    private DatabaseHttpServer server;
    private int port;
    private Connection connection;
    private Statement statement;

    @BeforeEach
    public void startServer() throws IOException, SQLException {
        assumeFalse(LiveSnowflake.enabled(), "the server under test is the local one");
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty("command.removeEnabled", "true");
        config.setProperty(EngineConfig.PROP_STAGE_INTERNAL_LOCAL_ROOT, work.resolve("stages").toString());
        server = new DatabaseHttpServer(config);
        server.start();
        connection = connect("127.0.0.1");
        statement = connection.createStatement();
        statement.execute("CREATE OR REPLACE DATABASE sot_db");
        statement.execute("CREATE STAGE sot_db.public.st");
    }

    @AfterEach
    public void stopServer() throws SQLException {
        if (connection != null) {
            connection.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    private Connection connect(final String host) throws SQLException {
        final Properties properties = new Properties();
        properties.put("user", "any_user");
        properties.put("password", "any_password");
        properties.put("disablePlatformDetection", "true");
        return DriverManager.getConnection("jdbc:snowflake://" + host + ":" + port + "/?account=frostlake&ssl=off",
            properties);
    }

    /** A statement's rows, the named columns joined by {@code |}. */
    private static List<String> rows(final Statement on, final String sql, final String... columns)
            throws SQLException {
        final List<String> rows = new ArrayList<String>();
        try (ResultSet rs = on.executeQuery(sql)) {
            while (rs.next()) {
                final StringBuilder row = new StringBuilder();
                for (final String column : columns) {
                    row.append(row.length() > 0 ? "|" : "").append(rs.getString(column));
                }
                rows.add(row.toString());
            }
        }
        return rows;
    }

    private static byte[] random(final int size) {
        final byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    /** Puts a file and gets it back, by the name it has. */
    private void roundTrip(final String stage, final String name, final byte[] content, final String markers)
            throws IOException, SQLException {
        final Path source = Files.createDirectories(work.resolve("in")).resolve(name);
        Files.write(source, content);
        final Path out = work.resolve("out");
        final String[] marker = markers.split("/", -1);
        assertEquals(List.of(name + "|UPLOADED|" + marker[0]), rows(statement, "PUT 'file://" + source + "' " + stage
            + " AUTO_COMPRESS = FALSE", "target", "status", "encryption"));
        assertEquals(List.of(name + "|DOWNLOADED|" + marker[1]), rows(statement, "GET " + stage + "/" + " 'file://"
            + out + "/'", "file", "status", "encryption"));
        assertArrayEquals(content, Files.readAllBytes(out.resolve(name)));
        statement.execute("REMOVE " + stage);
    }

    @Test
    public void filesOfAnySizeAndNameComeBackAsTheyWere() throws IOException, SQLException {
        roundTrip("@sot_db.public.st", "plain.bin", random(1000), "ENCRYPTED/DECRYPTED");
        roundTrip("@sot_db.public.st", "block.bin", random(4096), "ENCRYPTED/DECRYPTED");
        roundTrip("@sot_db.public.st", "a b+c#d&e%20\u00fc.bin", random(17), "ENCRYPTED/DECRYPTED");
        roundTrip("@sot_db.public.st", "empty.bin", new byte[0], "ENCRYPTED/DECRYPTED");
        // Past 16 MB the driver sends a file in parts.
        roundTrip("@sot_db.public.st", "large.bin", random(40_000_003), "ENCRYPTED/DECRYPTED");
        assertEquals(List.of(), asideFiles());
    }

    @Test
    public void aStageThatEncryptsItselfTakesFilesAsTheyAre() throws IOException, SQLException {
        statement.execute("CREATE STAGE sot_db.public.sse ENCRYPTION = (TYPE = 'SNOWFLAKE_SSE')");
        roundTrip("@sot_db.public.sse", "small.bin", random(1000), "/");
        roundTrip("@sot_db.public.sse", "large.bin", random(20_000_000), "/");
    }

    @Test
    public void theServersNameServesAsItsAddressDoes() throws IOException, SQLException {
        final Path source = work.resolve("n.csv");
        Files.write(source, "1\n".getBytes(StandardCharsets.UTF_8));
        try (Connection named = connect("localhost"); Statement on = named.createStatement()) {
            assertEquals(List.of("UPLOADED"), rows(on, "PUT 'file://" + source + "' @sot_db.public.st/d", "status"));
        }
        assertEquals(List.of("st/d/n.csv.gz"), rows(statement, "LIST @sot_db.public.st", "name"));
    }

    @Test
    public void aFileAlreadyThereIsSkippedUnlessOverwritten() throws IOException, SQLException {
        final Path source = work.resolve("s.csv");
        Files.write(source, "1\n".getBytes(StandardCharsets.UTF_8));
        final String put = "PUT 'file://" + source + "' @sot_db.public.st/d";
        assertEquals(List.of("UPLOADED"), rows(statement, put, "status"));
        Files.write(source, "another\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of("SKIPPED"), rows(statement, put, "status"));
        assertEquals(List.of("UPLOADED"), rows(statement, put + " OVERWRITE = TRUE", "status"));
        assertEquals(List.of("another"), rows(statement, "SELECT $1 AS c FROM @sot_db.public.st/d", "C"));
        // A download whose file is already there unchanged is skipped; one that changed is not.
        final Path out = work.resolve("out");
        final String get = "GET @sot_db.public.st/d 'file://" + out + "/'";
        assertEquals(List.of("DOWNLOADED"), rows(statement, get, "status"));
        assertEquals(List.of("SKIPPED"), rows(statement, get, "status"));
        assertEquals(List.of("UPLOADED"), rows(statement, put + " OVERWRITE = TRUE", "status"));
        Files.write(out.resolve("s.csv.gz"), new byte[] {1, 2, 3});
        assertEquals(List.of("DOWNLOADED"), rows(statement, get, "status"));
    }

    @Test
    public void aPutIntoAStageThatIsNotThereIsRefused() throws IOException {
        final Path source = work.resolve("m.csv");
        Files.write(source, "1\n".getBytes(StandardCharsets.UTF_8));
        final SQLException refused = assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                rows(statement, "PUT 'file://" + source + "' @sot_db.public.missing", "status");
            }
        });
        assertTrue(refused.getMessage().contains("does not exist or not authorized"), refused.getMessage());
    }

    @Test
    public void aFileIsInItsStageOnlyOnceItIsWhole() throws IOException, SQLException {
        final JsonNode transfer = put("@sot_db.public.st");
        final String list = "LIST @sot_db.public.st";
        try (Socket socket = new Socket("127.0.0.1", port)) {
            final OutputStream out = socket.getOutputStream();
            out.write(("PUT " + objectPath(transfer, "h.csv") + " HTTP/1.1\r\nHost: 127.0.0.1:" + port
                + "\r\nContent-Length: 8\r\nConnection: close\r\n\r\n1,a\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            awaitAsideFile();
            // Half a file is received: other sessions see none of it, and do not wait for the rest.
            assertEquals(List.of(), rows(statement, list, "name"));
            out.write("2,b\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            final String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(answer.startsWith("HTTP/1.1 200"), answer);
        }
        // A stage that encrypts on the client lists a file's encrypted size.
        assertEquals(List.of("st/h.csv|16"), rows(statement, list, "name", "size"));
    }

    @Test
    public void anUploadCutShortLeavesNothing() throws IOException, SQLException, InterruptedException {
        final JsonNode transfer = put("@sot_db.public.st");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            final OutputStream out = socket.getOutputStream();
            out.write(("PUT " + objectPath(transfer, "h.csv") + " HTTP/1.1\r\nHost: 127.0.0.1:" + port
                + "\r\nContent-Length: 8\r\nConnection: close\r\n\r\n1,a\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            awaitAsideFile();
        }
        while (!asideFiles().isEmpty()) {
            Thread.sleep(10);
        }
        assertEquals(List.of(), rows(statement, "LIST @sot_db.public.st", "name"));
    }

    @Test
    public void onlyATransfersOwnRequestsAreServed() throws IOException, SQLException {
        assertEquals(404, status("PUT", "/stage-objects/FROSTLAKE_STAGES/no-such-transfer/h.csv"));
        assertEquals(404, status("GET", "/stage-objects/FROSTLAKE_STAGES?prefix=no-such-transfer/"));
        assertEquals(404, status("GET", "/stage-objects/FROSTLAKE_STAGES"));
        assertEquals(404, status("GET", "/stage-objects/"));
        final JsonNode transfer = put("@sot_db.public.st");
        // A PUT's transfer gives nothing out, and its stage, dropped meanwhile, takes nothing in.
        assertEquals(405, status("GET", objectPath(transfer, "h.csv")));
        // No name leaves the stage's directory.
        assertEquals(200, status("PUT", objectPath(transfer, "..%2F..%2Fh.csv")));
        assertTrue(Files.notExists(work.resolve("h.csv")));
        statement.execute("DROP STAGE sot_db.public.st");
        assertEquals(400, status("PUT", objectPath(transfer, "h.csv")));
    }

    @Test
    public void aClientAsksWhetherAFileIsThereBeforeItSendsIt() throws IOException, SQLException {
        assertEquals(404, status("HEAD", objectPath(put("@sot_db.public.st"), "h.csv")));
        final Path source = work.resolve("h.csv");
        Files.write(source, random(100));
        statement.execute("PUT 'file://" + source + "' @sot_db.public.st AUTO_COMPRESS = FALSE");
        final HttpURLConnection head = open("HEAD", objectPath(put("@sot_db.public.st"), "h.csv"));
        assertEquals(200, head.getResponseCode());
        // The size it would have as sent, encrypted as the stage's files travel.
        assertEquals("112", head.getHeaderField("Content-Length"));
    }

    @Test
    public void theBucketIsNotReachedAtAnAcceleratedAddress() throws IOException {
        final HttpURLConnection asked = open("GET", "/stage-objects/FROSTLAKE_STAGES?accelerate");
        assertEquals(200, asked.getResponseCode());
        try (InputStream in = asked.getInputStream()) {
            assertTrue(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains("<AccelerateConfiguration"));
        }
    }

    @Test
    public void aDownloadsTagIsTheDigestOfTheBytesItTravelsAs() throws IOException, SQLException,
            NoSuchAlgorithmException {
        final Path source = work.resolve("d.csv");
        Files.write(source, random(5000));
        statement.execute("PUT 'file://" + source + "' @sot_db.public.st AUTO_COMPRESS = FALSE");
        final JsonNode transfer = transfer("JDBC", "4.4.1", "GET @sot_db.public.st/d.csv 'file:///tmp/'");
        final HttpURLConnection got = open("GET", objectPath(transfer, "d.csv"));
        assertEquals(200, got.getResponseCode());
        final byte[] sent;
        try (InputStream in = got.getInputStream()) {
            sent = in.readAllBytes();
        }
        // Encrypted, so not the file's own bytes; a client that checks a download compares the tag with these.
        assertTrue(sent.length > 5000);
        assertEquals("\"" + String.format(Locale.ROOT, "%032x",
            new BigInteger(1, MessageDigest.getInstance("MD5").digest(sent))) + "\"", got.getHeaderField("ETag"));
    }

    @Test
    public void anotherDriverIsGivenTheStagesDirectory() throws IOException {
        assertEquals("LOCAL_FS", transfer("Go", "1.14.0", "PUT 'file:///tmp/h.csv' @sot_db.public.st")
            .path("stageInfo").path("locationType").asString());
        assertEquals("LOCAL_FS", transfer("JDBC", "3.24.0", "PUT 'file:///tmp/h.csv' @sot_db.public.st")
            .path("stageInfo").path("locationType").asString());
        assertEquals("S3", put("@sot_db.public.st").path("stageInfo").path("locationType").asString());
    }

    private JsonNode put(final String stage) throws IOException {
        return transfer("JDBC", "4.4.1", "PUT 'file:///tmp/h.csv' " + stage);
    }

    /** What a driver that names itself so is answered for a file statement. */
    private JsonNode transfer(final String client, final String version, final String sql) throws IOException {
        final JsonNode login = post("/session/v1/login-request", null, "{\"data\":{\"CLIENT_APP_ID\":\"" + client
            + "\",\"CLIENT_APP_VERSION\":\"" + version + "\",\"LOGIN_NAME\":\"u\",\"PASSWORD\":\"p\"}}");
        final JsonNode answer = post("/queries/v1/query-request", login.path("data").path("token").asString(),
            "{\"sqlText\":\"" + sql + "\"}");
        assertTrue(answer.path("success").asBoolean(), answer.toString());
        return answer.path("data");
    }

    private JsonNode post(final String path, final String token, final String body) throws IOException {
        final HttpURLConnection request = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path)
            .openConnection();
        request.setRequestMethod("POST");
        request.setDoOutput(true);
        request.setRequestProperty("Content-Type", "application/json");
        if (token != null) {
            request.setRequestProperty("Authorization", "Snowflake Token=\"" + token + "\"");
        }
        request.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        try (InputStream in = request.getInputStream()) {
            return MAPPER.readTree(in.readAllBytes());
        }
    }

    private static String objectPath(final JsonNode transfer, final String name) {
        return "/stage-objects/" + transfer.path("stageInfo").path("location").asString() + name;
    }

    private int status(final String method, final String path) throws IOException {
        return open(method, path).getResponseCode();
    }

    /** A request sent, its answer not yet read. */
    private HttpURLConnection open(final String method, final String path) throws IOException {
        final HttpURLConnection request = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path)
            .openConnection();
        request.setRequestMethod(method);
        if ("PUT".equals(method)) {
            request.setDoOutput(true);
            request.getOutputStream().write(new byte[] {'1'});
        }
        return request;
    }

    /** The files this server's transfers hold aside. */
    private List<String> asideFiles() throws IOException {
        final List<String> files = new ArrayList<String>();
        final Path aside = server.transferDirectory();
        if (aside != null) {
            try (DirectoryStream<Path> held = Files.newDirectoryStream(aside)) {
                for (final Path file : held) {
                    files.add(file.getFileName().toString() + ":" + Files.size(file));
                }
            }
        }
        return files;
    }

    /** Waits until a transfer's first bytes are received. */
    private void awaitAsideFile() throws IOException {
        while (asideFiles().isEmpty() || asideFiles().get(0).endsWith(":0")) {
            Thread.onSpinWait();
        }
    }
}
